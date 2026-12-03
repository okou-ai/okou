import { createHash, randomUUID } from "node:crypto";

import {
  billingRedeemCodeContract,
  billingStatusContract,
} from "@okouai/api-contracts/contracts/billing";
import { http, HttpResponse } from "msw";

import { apiTestStripeCustomerId } from "../../../__tests__/mocks";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { mockEnv, mockOptionalEnv } from "../../../lib/env";
import { server } from "../../../mocks/server";
import { createRouteMocks } from "./helpers/route-test";
import { billingRedeemCodeRoutes } from "../billing-redeem-code";
import { ClerkUserNotFoundTestError } from "./helpers/clerk-users";
import { createBddApi } from "./helpers/api-bdd";
import { updateFeatureSwitchesForUser } from "./helpers/feature-switches";
import { postSubscriptionInvoicePaid } from "./helpers/stripe-billing-webhook";
import { billingStatusRoutes } from "../billing-status";
import { now } from "../../../lib/time";

const context = testContext();
const mocks = createRouteMocks(context);

const ATOM_URL = "https://atom.example.test";
const ATOM_MACHINE_SECRET_KEY = "msk_test_atom";
const ATOM_M2M_TOKEN = "mt_test_atom";

interface SessionFixture {
  readonly userId: string;
  readonly orgId: string;
  readonly email: string;
}

// The payload carries random identifiers, so a bare secret length would match
// them by chance without proving anything about the secret. Only derivatives
// that reproduce the value itself are meaningful evidence of a leak.
function expectValueFree(payload: string, values: readonly string[]): void {
  for (const value of values) {
    const forbiddenDerivatives = [
      value,
      createHash("sha256").update(value).digest("hex"),
      JSON.stringify(value),
    ];
    for (const derivative of forbiddenDerivatives) {
      expect(payload).not.toContain(derivative);
    }
  }
}

async function setAdminSession(): Promise<SessionFixture> {
  const userId = `user_${randomUUID()}`;
  const fixture = {
    userId,
    orgId: `org_${randomUUID()}`,
    email: `${userId}@example.test`,
  };
  await createBddApi(context).provisionWorkspace({
    ...fixture,
    orgRole: "org:admin",
  });
  context.mocks.clerk.users.getUser.mockResolvedValue({
    id: fixture.userId,
    primaryEmailAddressId: `email_${fixture.userId}`,
    emailAddresses: [
      {
        id: `email_${fixture.userId}`,
        emailAddress: fixture.email,
      },
    ],
  });
  return fixture;
}

describe("POST /api/billing/redeem-code", () => {
  beforeEach(() => {
    mockOptionalEnv("ATOM_URL", ATOM_URL);
    mockOptionalEnv("OKOU_MACHINE_SECRET_KEY", ATOM_MACHINE_SECRET_KEY);
    context.mocks.clerk.m2m.createToken.mockResolvedValue({
      token: ATOM_M2M_TOKEN,
    });
  });

  it.each(["pro", "team"] as const)(
    "does not consume a code for a %s workspace when usage pack gifts are disabled",
    async (tier) => {
      const fixture = await setAdminSession();
      await updateFeatureSwitchesForUser(context, fixture, {
        usagePackGiftCodes: false,
      });
      await postSubscriptionInvoicePaid(context.signal, {
        ...fixture,
        tier,
        customerId: apiTestStripeCustomerId(fixture.orgId),
        subscriptionId: `sub_${randomUUID()}`,
        currentPeriodEnd: new Date(now() + 30 * 86_400_000),
      });
      let calledAtom = false;
      server.use(
        http.post(`${ATOM_URL}/api/redeem-codes/consume`, () => {
          calledAtom = true;
          return HttpResponse.json({ ok: true });
        }),
      );

      const response = await accept(
        setupApp({ context, routes: billingRedeemCodeRoutes })(
          billingRedeemCodeContract,
        ).create({
          body: { code: "PRO-CAMPAIGN" },
          headers: { authorization: "Bearer clerk-session" },
        }),
        [200],
      );
      expect(response.body).toStrictEqual({ redeemed: false });
      expect(calledAtom).toBeFalsy();
      expect(context.mocks.clerk.m2m.createToken).not.toHaveBeenCalled();
      const status = await accept(
        setupApp({ context, routes: billingStatusRoutes })(
          billingStatusContract,
        ).get({ headers: { authorization: "Bearer clerk-session" } }),
        [200],
      );
      expect(status.body).toMatchObject({ tier, hasSubscription: true });
    },
  );

  it.each(["pro", "team"] as const)(
    "redeems only a member pack for a %s workspace by default",
    async (tier) => {
      const app = setupApp({
        context,
        routes: [...billingRedeemCodeRoutes, ...billingStatusRoutes],
      });
      const fixture = await setAdminSession();
      await postSubscriptionInvoicePaid(context.signal, {
        ...fixture,
        tier,
        customerId: apiTestStripeCustomerId(fixture.orgId),
        subscriptionId: `sub_${randomUUID()}`,
        currentPeriodEnd: new Date(now() + 30 * 86_400_000),
      });
      const gift = {
        planId: null,
        creditAmount: 750,
        subscriptionDurationDays: 7,
      };
      const requests: unknown[] = [];
      server.use(
        http.post(
          `${ATOM_URL}/api/redeem-codes/consume-usage-pack`,
          async ({ request }) => {
            expect(request.headers.get("authorization")).toBe(
              `Bearer ${ATOM_M2M_TOKEN}`,
            );
            const body: unknown = await request.json();
            requests.push(body);
            if (requests.length === 1) {
              return HttpResponse.json({
                redemption: {
                  ...gift,
                  org_id: fixture.orgId,
                  stripeInvoiceId: "in_private",
                },
              });
            }
            // Atom returns 204 for a bundled code. A missing service route returns 404.
            return new HttpResponse(null, {
              status: requests.length === 2 ? 204 : 404,
            });
          },
        ),
      );
      const client = app(billingRedeemCodeContract);
      const headers = { authorization: "Bearer clerk-session" };
      const redeem = (code: string) => {
        return client.create({
          headers,
          body: { code, expectedOrgId: fixture.orgId },
        });
      };
      const pack = await accept(redeem("PACK-GIFT"), [200]);
      expect(pack.body).toStrictEqual({ redeemed: true, gift });
      const bundle = await accept(redeem("TEAM-GIFT"), [200]);
      expect(bundle.body).toStrictEqual({ redeemed: false });
      const unavailable = await accept(redeem("PACK-GIFT"), [503]);
      expect(unavailable.body).toStrictEqual({
        error: {
          code: "PROVIDER_UNAVAILABLE",
          message: "Redeem service unavailable",
        },
      });
      expect(requests).toStrictEqual(
        ["PACK-GIFT", "TEAM-GIFT", "PACK-GIFT"].map((code) => {
          return {
            code,
            org_id: fixture.orgId,
            user_id: fixture.userId,
            email: fixture.email,
          };
        }),
      );
      const status = await accept(
        app(billingStatusContract).get({ headers }),
        [200],
      );
      expect(status.body).toMatchObject({ tier, hasSubscription: true });
    },
  );

  it("redeems for a free workspace after onboarding is complete", async () => {
    const fixture = await setAdminSession();
    await createBddApi(context).completeOnboarding({
      ...fixture,
      orgRole: "org:admin",
    });
    let redeemedCode: unknown;
    server.use(
      http.post(`${ATOM_URL}/api/redeem-codes/consume`, async ({ request }) => {
        redeemedCode = await request.json();
        return HttpResponse.json({ ok: true });
      }),
    );

    const response = await accept(
      setupApp({ context, routes: billingRedeemCodeRoutes })(
        billingRedeemCodeContract,
      ).create({
        body: { code: "PRO-CAMPAIGN" },
        headers: { authorization: "Bearer clerk-session" },
      }),
      [200],
    );
    expect(response.body).toStrictEqual({ redeemed: true });
    expect(redeemedCode).toMatchObject({
      code: "PRO-CAMPAIGN",
      org_id: fixture.orgId,
      user_id: fixture.userId,
    });
  });

  it("returns 401 when not authenticated", async () => {
    const client = setupApp({ context, routes: billingRedeemCodeRoutes })(
      billingRedeemCodeContract,
    );

    const response = await accept(
      client.create({
        body: { code: "YUMA-123" },
        headers: {},
      }),
      [401],
    );

    expect(response.body).toStrictEqual({
      error: {
        message: "Not authenticated",
        code: "UNAUTHORIZED",
      },
    });
  });

  it("returns 403 for a non-admin org member", async () => {
    let calledAtom = false;
    server.use(
      http.post(`${ATOM_URL}/api/redeem-codes/consume`, () => {
        calledAtom = true;
        return HttpResponse.json({ ok: true });
      }),
    );
    mocks.clerk.session(
      `user_${randomUUID()}`,
      `org_${randomUUID()}`,
      "org:member",
    );

    const client = setupApp({ context, routes: billingRedeemCodeRoutes })(
      billingRedeemCodeContract,
    );
    const response = await accept(
      client.create({
        body: { code: "YUMA-123" },
        headers: { authorization: "Bearer clerk-session" },
      }),
      [403],
    );

    expect(response.body).toStrictEqual({
      error: {
        message: "Only org admins can manage billing",
        code: "FORBIDDEN",
      },
    });
    expect(calledAtom).toBeFalsy();
    expect(context.mocks.clerk.m2m.createToken).not.toHaveBeenCalled();
  });

  it("returns 503 when ATOM_URL is not configured", async () => {
    mockOptionalEnv("ATOM_URL", undefined);
    mockEnv("ENV", "production");
    await setAdminSession();

    const client = setupApp({ context, routes: billingRedeemCodeRoutes })(
      billingRedeemCodeContract,
    );
    const response = await accept(
      client.create({
        body: { code: "YUMA-123" },
        headers: { authorization: "Bearer clerk-session" },
      }),
      [503],
    );

    expect(response.body).toStrictEqual({
      error: {
        message: "Redeem service not configured",
        code: "PROVIDER_UNAVAILABLE",
      },
    });
    expect(context.mocks.clerk.m2m.createToken).not.toHaveBeenCalled();
  });

  it("returns 503 when Atom Clerk M2M auth is not configured", async () => {
    mockOptionalEnv("OKOU_MACHINE_SECRET_KEY", undefined);
    await setAdminSession();

    const client = setupApp({ context, routes: billingRedeemCodeRoutes })(
      billingRedeemCodeContract,
    );
    const response = await accept(
      client.create({
        body: { code: "YUMA-123" },
        headers: { authorization: "Bearer clerk-session" },
      }),
      [503],
    );

    expect(response.body).toStrictEqual({
      error: {
        message: "Redeem service not configured",
        code: "PROVIDER_UNAVAILABLE",
      },
    });
    expect(context.mocks.clerk.m2m.createToken).not.toHaveBeenCalled();
  });

  it("returns 503 when Atom Clerk M2M auth fails", async () => {
    let calledAtom = false;
    server.use(
      http.post(`${ATOM_URL}/api/redeem-codes/consume`, () => {
        calledAtom = true;
        return HttpResponse.json({ ok: true });
      }),
    );
    context.mocks.clerk.m2m.createToken.mockRejectedValueOnce(
      new Error("M2M unavailable"),
    );
    await setAdminSession();

    const client = setupApp({ context, routes: billingRedeemCodeRoutes })(
      billingRedeemCodeContract,
    );
    const response = await accept(
      client.create({
        body: { code: "YUMA-123" },
        headers: { authorization: "Bearer clerk-session" },
      }),
      [503],
    );

    expect(response.body).toStrictEqual({
      error: {
        message: "Redeem service authentication unavailable",
        code: "PROVIDER_UNAVAILABLE",
      },
    });
    expect(calledAtom).toBeFalsy();
  });

  it("returns 503 when Atom cannot be reached", async () => {
    server.use(
      http.post(`${ATOM_URL}/api/redeem-codes/consume`, () => {
        return HttpResponse.error();
      }),
    );
    await setAdminSession();

    const client = setupApp({ context, routes: billingRedeemCodeRoutes })(
      billingRedeemCodeContract,
    );
    const response = await accept(
      client.create({
        body: { code: "YUMA-123" },
        headers: { authorization: "Bearer clerk-session" },
      }),
      [503],
    );

    expect(response.body).toStrictEqual({
      error: {
        message: "Redeem service unavailable",
        code: "PROVIDER_UNAVAILABLE",
      },
    });
  });

  it("returns 400 when Atom rejects the redeem code", async () => {
    server.use(
      http.post(`${ATOM_URL}/api/redeem-codes/consume`, () => {
        return HttpResponse.json({ error: "invalid code" }, { status: 404 });
      }),
    );
    await setAdminSession();

    const client = setupApp({ context, routes: billingRedeemCodeRoutes })(
      billingRedeemCodeContract,
    );
    const response = await accept(
      client.create({
        body: { code: "YUMA-123" },
        headers: { authorization: "Bearer clerk-session" },
      }),
      [400],
    );

    expect(response.body).toStrictEqual({
      error: {
        message: "Invalid redeem code",
        code: "BAD_REQUEST",
      },
    });
  });

  it.each([
    [
      "already used",
      { error: { code: "already_used" } },
      409,
      "This redeem code has already been used",
    ],
    [
      "inactive",
      { code: "code_inactive" },
      409,
      "This redeem code is no longer active",
    ],
    [
      "expired",
      { error_code: "code_expired" },
      410,
      "This redeem code has expired",
    ],
    [
      "not eligible",
      { code: "org_mismatch" },
      403,
      "This code is not eligible for this workspace",
    ],
    [
      "unknown",
      { error: { code: "atom_internal_business_error" } },
      400,
      "Redeem code could not be redeemed",
    ],
  ])(
    "returns a stable message when Atom reports %s",
    async (_caseName, body, status, message) => {
      server.use(
        http.post(`${ATOM_URL}/api/redeem-codes/consume`, () => {
          return HttpResponse.json(body, { status });
        }),
      );
      await setAdminSession();

      const client = setupApp({ context, routes: billingRedeemCodeRoutes })(
        billingRedeemCodeContract,
      );
      const response = await accept(
        client.create({
          body: { code: "YUMA-123" },
          headers: { authorization: "Bearer clerk-session" },
        }),
        [400],
      );

      expect(response.body).toStrictEqual({
        error: {
          message,
          code: "BAD_REQUEST",
        },
      });
    },
  );

  it.each([
    ["missing user", new ClerkUserNotFoundTestError()],
    ["provider failure", new Error("Clerk unavailable")],
  ])("preserves the unavailable response for %s", async (_label, error) => {
    const fixture = await setAdminSession();
    context.mocks.clerk.users.getUser.mockRejectedValue(error);
    let calledAtom = false;
    server.use(
      http.post(`${ATOM_URL}/api/redeem-codes/consume`, () => {
        calledAtom = true;
        return HttpResponse.json({ ok: true });
      }),
    );
    const response = await accept(
      setupApp({ context, routes: billingRedeemCodeRoutes })(
        billingRedeemCodeContract,
      ).create({
        body: { code: "YUMA-123" },
        headers: { authorization: "Bearer clerk-session" },
      }),
      [503],
    );
    expect(response.body).toStrictEqual({
      error: {
        code: "PROVIDER_UNAVAILABLE",
        message: "Redeem service user unavailable",
      },
    });
    expect(context.mocks.clerk.users.getUser).toHaveBeenCalledExactlyOnceWith(
      fixture.userId,
    );
    expect(context.mocks.clerk.m2m.createToken).not.toHaveBeenCalled();
    expect(calledAtom).toBeFalsy();
  });

  it.each([true, false])(
    "redeems a code with a primary-email match of %s",
    async (hasPrimary) => {
      const fixture = await setAdminSession();
      context.mocks.clerk.users.getUser.mockResolvedValue({
        id: fixture.userId,
        primaryEmailAddressId: hasPrimary ? "primary" : "deleted-primary",
        emailAddresses: hasPrimary
          ? [
              { id: "secondary", emailAddress: `secondary-${fixture.email}` },
              { id: "primary", emailAddress: fixture.email },
            ]
          : [{ id: "secondary", emailAddress: fixture.email }],
      });
      let requestedBody: unknown = null;
      let requestedAuthorization: string | null = null;
      server.use(
        http.post(
          `${ATOM_URL}/api/redeem-codes/consume`,
          async ({ request }) => {
            requestedAuthorization = request.headers.get("authorization");
            requestedBody = await request.json();
            return HttpResponse.json({ ok: true });
          },
        ),
      );

      const client = setupApp({ context, routes: billingRedeemCodeRoutes })(
        billingRedeemCodeContract,
      );
      const response = await accept(
        client.create({
          body: { code: " YUMA-123 " },
          headers: { authorization: "Bearer clerk-session" },
        }),
        [200],
      );

      expect(response.body).toStrictEqual({ redeemed: true });
      expect(context.mocks.clerk.users.getUser).toHaveBeenCalledExactlyOnceWith(
        fixture.userId,
      );
      expect(context.mocks.clerk.m2m.createToken).toHaveBeenCalledWith({
        machineSecretKey: ATOM_MACHINE_SECRET_KEY,
        secondsUntilExpiration: 3600,
        minRemainingTtlSeconds: 300,
      });
      expect(requestedAuthorization).toBe(`Bearer ${ATOM_M2M_TOKEN}`);
      expect(requestedBody).toStrictEqual({
        code: "YUMA-123",
        allowUsagePackOnly: true,
        email: fixture.email,
        org_id: fixture.orgId,
        user_id: fixture.userId,
      });
      expectValueFree(
        JSON.stringify({
          response: response.body,
          upstreamAuthorization: requestedAuthorization,
          upstreamBody: requestedBody,
        }),
        [ATOM_MACHINE_SECRET_KEY],
      );
    },
  );
  it("rejects a different intended workspace before contacting Atom", async () => {
    await setAdminSession();
    const client = setupApp({ context, routes: billingRedeemCodeRoutes })(
      billingRedeemCodeContract,
    );
    const response = await accept(
      client.create({
        body: { code: "PRO-GIFT", expectedOrgId: "org_other" },
        headers: { authorization: "Bearer clerk-session" },
      }),
      [403],
    );
    expect(response.body.error.code).toBe("FORBIDDEN");
    expect(context.mocks.clerk.m2m.createToken).not.toHaveBeenCalled();
  });

  it("does not consume a gift when the user has disabled the gift page", async () => {
    const fixture = await setAdminSession();
    await updateFeatureSwitchesForUser(context, fixture, {
      giftRedemptionPage: false,
    });
    const client = setupApp({ context, routes: billingRedeemCodeRoutes })(
      billingRedeemCodeContract,
    );
    const response = await accept(
      client.create({
        body: { code: "PRO-GIFT", expectedOrgId: fixture.orgId },
        headers: { authorization: "Bearer clerk-session" },
      }),
      [403],
    );
    expect(response.body.error.message).toBe(
      "Gift redemption page unavailable for this workspace",
    );
    expect(context.mocks.clerk.m2m.createToken).not.toHaveBeenCalled();
  });

  it.each([
    [
      "pro",
      { subscriptionDurationDays: 7 },
      { subscriptionDurationMonths: null },
    ],
    ["team", { subscriptionDurationMonths: 1 }, {}],
    [
      null,
      { subscriptionDurationDays: 7 },
      { subscriptionDurationMonths: null },
    ],
  ])(
    "returns only the intended workspace's public gift details (%j)",
    async (planId, duration, storedFields) => {
      const app = setupApp({
        context,
        routes: billingRedeemCodeRoutes,
      });
      const fixture = await setAdminSession();
      const gift = {
        planId,
        creditAmount: 5000,
        ...duration,
      };
      server.use(
        http.post(
          `${ATOM_URL}/api/redeem-codes/consume`,
          async ({ request }) => {
            await expect(request.json()).resolves.toMatchObject({
              allowUsagePackOnly: true,
            });
            return HttpResponse.json({
              redemption: {
                ...gift,
                ...storedFields,
                org_id: fixture.orgId,
                stripeInvoiceId: "in_private",
              },
            });
          },
        ),
      );
      const client = app(billingRedeemCodeContract);
      const response = await accept(
        client.create({
          body: { code: "PRO-GIFT", expectedOrgId: fixture.orgId },
          headers: { authorization: "Bearer clerk-session" },
        }),
        [200],
      );
      expect(response.body).toStrictEqual({ redeemed: true, gift });
    },
  );
  it.each([
    {
      redemption: {
        org_id: "org_other",
        planId: "pro",
        creditAmount: 5000,
        subscriptionDurationMonths: 1,
      },
    },
    { ok: true },
  ])(
    "never exposes another workspace’s grant or retries a completed redemption without a receipt",
    async (atomBody) => {
      const app = setupApp({
        context,
        routes: billingRedeemCodeRoutes,
      });
      const fixture = await setAdminSession();
      let consumed = 0;
      server.use(
        http.post(`${ATOM_URL}/api/redeem-codes/consume`, () => {
          consumed += 1;
          return HttpResponse.json(atomBody);
        }),
      );
      const response = await accept(
        app(billingRedeemCodeContract).create({
          body: { code: "PRO-GIFT", expectedOrgId: fixture.orgId },
          headers: { authorization: "Bearer clerk-session" },
        }),
        [200],
      );
      expect(response.body).toStrictEqual({ redeemed: true });
      expect(consumed).toBe(1);
    },
  );
});
