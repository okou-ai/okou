import { userModelPreferenceContract } from "@okouai/api-contracts/contracts/user-model-preference";
import { randomUUID } from "node:crypto";
import { expect } from "vitest";

import { accept, type TestContext } from "../../../../__tests__/test-context";
import { setupApp } from "../../../../__tests__/test-helpers";
import { createAppWithRoutes } from "../../../../app-factory-core";
import { mockEnv } from "../../../../lib/env";
import { now, nowDate } from "../../../../lib/time";
import { flushWaitUntilForTest } from "../../../context/wait-until";
import { userModelPreferenceRoutes } from "../../user-model-preference";
import { webhooksStripeRoutes } from "../../webhooks-stripe";
import { createBddApi, type ApiTestUser } from "./api-bdd";
import { createWebhookCallbackApi } from "./api-bdd-webhooks";
import { mockClerkUsers } from "./clerk-users";
import { tokenRequest } from "./public-image-run";
import { publicPlanLifecycle } from "./public-plan-lifecycle";
import { createRouteMocks } from "./route-test";

export function createImageResponseFixture(context: TestContext) {
  const AUTH_HEADERS = Object.freeze({ authorization: "Bearer clerk-session" });
  const PRIVATE_BUCKET = "private-artifacts-test";
  const ONE_DAY_MS = 24 * 60 * 60 * 1000;
  const THIRTY_DAYS_MS = 30 * 24 * 60 * 60 * 1000;
  const userModelPreference = setupApp({
    context,
    routes: userModelPreferenceRoutes,
  })(userModelPreferenceContract);

  function signIn(actor: ApiTestUser): void {
    if (!actor.orgId) {
      throw new Error("Expected an org-scoped actor");
    }
    createRouteMocks(context).clerk.session(
      actor.userId,
      actor.orgId,
      actor.orgRole ?? "org:admin",
    );
  }

  function configureOpenAiImageEnv(): void {
    mockEnv("OPENAI_API_KEY", "test-openai-key");
    mockEnv("R2_PRIVATE_ARTIFACTS_BUCKET_NAME", PRIVATE_BUCKET);
    context.mocks.ably.createTokenRequest.mockResolvedValue(tokenRequest);
    context.mocks.ably.publish.mockResolvedValue(undefined);
    context.mocks.s3.send.mockResolvedValue({});
  }

  async function createFundedOpenAiAdmin(
    credits = 10_000,
  ): Promise<ApiTestUser & { readonly orgId: string }> {
    createWebhookCallbackApi(context).configureStripeBillingEnv();
    configureOpenAiImageEnv();
    const bdd = createBddApi(context);
    const admin = bdd.user({ orgRole: "org:admin" });
    if (!admin.orgId) {
      throw new Error("Expected an org-scoped admin");
    }
    const onboarded = await bdd.completeOnboarding(admin);
    expect(onboarded.status).toBe(200);
    await publicPlanLifecycle(context, admin).update("active");
    mockClerkUsers(context, [{ id: admin.userId, createdAt: now() }]);

    const stripeApp = createAppWithRoutes({
      signal: context.signal,
      routes: webhooksStripeRoutes,
    });
    const amountCents = Math.floor(credits / 10);
    const stripeEvent = {
      id: `evt_oai_credits_${randomUUID()}`,
      type: "checkout.session.completed",
      created: Math.floor(now() / 1000),
      data: {
        object: {
          id: `cs_oai_${randomUUID()}`,
          invoice: null,
          subscription: null,
          customer: null,
          mode: "payment",
          payment_status: "paid",
          amount_subtotal: amountCents,
          amount_total: amountCents,
          metadata: {
            purpose: "credit_purchase",
            orgId: admin.orgId,
            creditsAmountMode: "amount_total",
            creditsExpiresAt: new Date(
              nowDate().getTime() + THIRTY_DAYS_MS,
            ).toISOString(),
          },
        },
      },
    };
    context.mocks.stripe.webhooks.constructEventAsync.mockReturnValueOnce(
      stripeEvent,
    );
    const response = await stripeApp.request("/api/webhooks/stripe", {
      method: "POST",
      headers: { "stripe-signature": "t=1,v1=bdd" },
      body: JSON.stringify(stripeEvent),
    });
    expect(response.status).toBe(200);
    await flushWaitUntilForTest();

    signIn(admin);
    await accept(
      userModelPreference.update({
        headers: AUTH_HEADERS,
        body: {
          selectedModel: null,
          serviceTier: null,
          selectedImageModel: "gpt-image-2.5-flare",
        },
      }),
      [200],
    );
    context.mocks.s3.send.mockClear();
    context.mocks.ably.publish.mockClear();
    return { ...admin, orgId: admin.orgId };
  }

  return {
    AUTH_HEADERS,
    PRIVATE_BUCKET,
    ONE_DAY_MS,
    signIn,
    createFundedOpenAiAdmin,
  };
}
