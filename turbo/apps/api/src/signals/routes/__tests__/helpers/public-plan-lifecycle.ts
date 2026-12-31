import { randomUUID } from "node:crypto";
import { expect, onTestFinished } from "vitest";
import { apiTestStripeCustomerId } from "../../../../__tests__/mocks";
import type { TestContext } from "../../../../__tests__/test-context";
import { mockEnv } from "../../../../lib/env";
import { now } from "../../../../lib/time";
import type { ApiTestUser } from "./api-bdd";
import { createRunsApi } from "./api-bdd-runs";
import { createWebhookCallbackApi } from "./api-bdd-webhooks";
import { deliverSignedStripeEvent } from "./signed-stripe-event";
import { stripeGet } from "./stripe-requests";

/** A real Stripe subscription lifecycle; it issues no invoice or credit grant. */
export function publicPlanLifecycle(
  context: TestContext,
  actor: ApiTestUser,
  tier: "pro" | "team" = "pro",
  existing?: { readonly customerId: string; readonly subscriptionId: string },
  options?: { readonly stripeTransport?: "http" },
) {
  const useHttp = options?.stripeTransport === "http";
  // #52077: a workspace owns one Stripe customer from creation.
  const customerId =
    existing?.customerId ??
    (actor.orgId
      ? apiTestStripeCustomerId(actor.orgId)
      : `cus_plan_${randomUUID()}`);
  let subscriptionId = existing?.subscriptionId ?? `sub_plan_${randomUUID()}`;
  let created = existing !== undefined;
  let canceled = false;
  function configurePriceEnv() {
    mockEnv("OKOU_PRICE_PRO", "price_bdd_pro");
    mockEnv("OKOU_PRICE_TEAM", "price_bdd_team");
    mockEnv("OKOU_PRICE_CONCURRENCY", "price_bdd_concurrency");
  }
  async function postEvent(event: Readonly<Record<string, unknown>>) {
    if (useHttp) {
      configurePriceEnv();
      stripeGet(`customers/${customerId}`, {
        id: customerId,
        metadata: { orgId: actor.orgId },
      });
      await deliverSignedStripeEvent(context.signal, event, 200);
      return;
    }
    const webhooks = createWebhookCallbackApi(context);
    webhooks.configureStripeBillingEnv();
    await webhooks.postStripeEvent(event, [200]);
  }
  function mockClerkOrgLimit() {
    if (!actor.orgId) {
      return;
    }
    const clerkOrg = {
      id: actor.orgId,
      slug: `plan-${actor.orgId.slice(-8)}`,
      name: "Public plan lifecycle",
      createdBy: actor.userId,
      createdAt: now(),
      maxAllowedMemberships: 3,
    };
    context.mocks.clerk.organizations.getOrganization.mockResolvedValue(
      clerkOrg,
    );
    context.mocks.clerk.organizations.updateOrganization.mockImplementation(
      (organizationId: unknown, params: unknown) => {
        const limit =
          typeof params === "object" &&
          params !== null &&
          "maxAllowedMemberships" in params &&
          typeof params.maxAllowedMemberships === "number"
            ? params.maxAllowedMemberships
            : 0;
        return Promise.resolve({
          ...clerkOrg,
          id: typeof organizationId === "string" ? organizationId : clerkOrg.id,
          maxAllowedMemberships: limit,
        });
      },
    );
  }
  onTestFinished(async () => {
    if (!created) {
      return;
    }
    mockClerkOrgLimit();
    await postEvent({
      id: `evt_${randomUUID()}`,
      type: "customer.subscription.deleted",
      created: Math.floor(now() / 1000),
      data: {
        object: {
          id: subscriptionId,
          customer: customerId,
          status: "canceled",
          metadata: {},
        },
      },
    });
  });
  return {
    async update(
      status: "active" | "trialing" | "past_due" | "canceled",
      metadata: Readonly<Record<string, string>> = {},
    ) {
      // Stripe cancellation is terminal: its deletion event releases the old
      // subscription before the customer subscribes again under a new identity.
      if (canceled && status !== "canceled") {
        await postEvent({
          id: `evt_${randomUUID()}`,
          type: "customer.subscription.deleted",
          created: Math.floor(now() / 1000),
          data: {
            object: {
              id: subscriptionId,
              customer: customerId,
              status: "canceled",
              metadata: {},
            },
          },
        });
        subscriptionId = `sub_plan_${randomUUID()}`;
        created = false;
      }
      if (!useHttp) {
        context.mocks.stripe.customers.retrieve.mockResolvedValue({
          id: customerId,
          metadata: { orgId: actor.orgId },
        });
      }
      mockClerkOrgLimit();
      const subscription = {
        id: subscriptionId,
        customer: customerId,
        status,
        metadata,
        cancel_at_period_end: false,
        cancel_at: null,
        schedule: null,
        trial_end: null,
        items: {
          data: [
            {
              price: {
                id: tier === "team" ? "price_bdd_team" : "price_bdd_pro",
              },
            },
          ],
        },
      };
      if (!created) {
        await postEvent({
          id: `evt_${randomUUID()}`,
          type: "customer.subscription.created",
          created: Math.floor(now() / 1000),
          data: { object: { ...subscription, status: "active" } },
        });
        created = true;
      }
      await postEvent({
        id: `evt_${randomUUID()}`,
        type: "customer.subscription.updated",
        created: Math.floor(now() / 1000),
        data: { object: subscription },
      });
      canceled = status === "canceled";
      await expect(
        createRunsApi(context).readBillingStatus(actor),
      ).resolves.toMatchObject({
        tier,
        status: status === "canceled" ? "suspended" : "active",
      });
      return subscription;
    },
  };
}
