import { mockClerkUsers } from "./clerk-users";

import {
  billingCheckoutCompletionContract,
  billingPortalContract,
  billingStatusContract,
  type BillingStatusResponse,
} from "@okouai/api-contracts/contracts/billing";
import { featureSwitchesContract } from "@okouai/api-contracts/contracts/feature-switches";
import type StripeSDK from "stripe";

import { accept, type TestContext } from "../../../../__tests__/test-context";
import { setupApp } from "../../../../__tests__/test-helpers";
import {
  mockListStripeInvoices,
  mockStripeClient,
} from "../../../external/stripe-client";
import { billingCheckoutRoutes } from "../../billing-checkout";
import { billingPortalRoutes } from "../../billing-portal";
import { billingStatusRoutes } from "../../billing-status";
import { featureSwitchesRoutes } from "../../feature-switches";
import type { ApiTestUser } from "./api-bdd";
import { createRouteMocks } from "./route-test";

type ClerkOrgRole = "org:admin" | "org:member";

interface AuthHeaders {
  readonly authorization?: string;
}

interface ClerkUserProfile {
  readonly id: string;
  readonly createdAt: number;
  readonly emailAddresses: readonly {
    readonly id: string;
    readonly emailAddress: string;
  }[];
  readonly primaryEmailAddressId: string;
  readonly firstName: string;
  readonly lastName: string;
  readonly privateMetadata: Readonly<Record<string, unknown>>;
}

interface ClerkOrganizationMembership {
  readonly organization?: {
    readonly id: string;
  };
  readonly publicUserData?: {
    readonly userId: string;
  };
  readonly role: ClerkOrgRole;
  readonly createdAt: number;
}

interface StripeInvoice {
  readonly id: string;
  readonly number: string | null;
  readonly created: number;
  readonly amount_due: number;
  readonly amount_paid: number;
  readonly status: string | null;
  readonly attempted: boolean;
  readonly due_date: number | null;
  readonly hosted_invoice_url: string | null;
}

interface PortalBody {
  readonly returnUrl: string;
}

function authHeaders(actor: ApiTestUser | null): AuthHeaders {
  return actor ? { authorization: "Bearer clerk-session" } : {};
}

function clerkRole(actor: ApiTestUser): ClerkOrgRole | undefined {
  return actor.orgRole;
}

function clerkUserProfile(actor: ApiTestUser): ClerkUserProfile {
  const emailId = `email_${actor.userId}`;
  return {
    id: actor.userId,
    createdAt: Date.UTC(2025, 0, 1),
    emailAddresses: [{ id: emailId, emailAddress: actor.email }],
    primaryEmailAddressId: emailId,
    firstName: "BDD",
    lastName: "Actor",
    privateMetadata: {},
  };
}

function clerkOrganizationMemberships(
  actor: ApiTestUser,
): readonly ClerkOrganizationMembership[] {
  if (!actor.orgId) {
    return [];
  }

  return [
    {
      organization: { id: actor.orgId },
      publicUserData: { userId: actor.userId },
      role: actor.orgRole ?? "org:admin",
      createdAt: 1,
    },
  ];
}

function stripeInvoices(value: unknown): readonly StripeInvoice[] {
  if (typeof value !== "object" || value === null || !("data" in value)) {
    return [];
  }

  const { data } = value;
  if (!Array.isArray(data)) {
    return [];
  }

  return data.filter((invoice): invoice is StripeInvoice => {
    return (
      typeof invoice === "object" &&
      invoice !== null &&
      "id" in invoice &&
      "created" in invoice &&
      "amount_paid" in invoice &&
      typeof invoice.id === "string" &&
      typeof invoice.created === "number" &&
      typeof invoice.amount_paid === "number"
    );
  });
}

export function createBillingMediaApi(context: TestContext) {
  const routeMocks = createRouteMocks(context);
  mockStripeClient(context.mocks.stripe as unknown as StripeSDK);
  mockListStripeInvoices(async (customerId) => {
    return stripeInvoices(
      await context.mocks.stripe.invoices.list({
        customer: customerId,
        limit: 24,
      }),
    );
  });

  function authenticate(actor: ApiTestUser | null): AuthHeaders {
    if (!actor) {
      context.mocks.clerk.authenticateRequest.mockResolvedValue({
        isAuthenticated: false,
      });
      return {};
    }

    routeMocks.clerk.session(actor.userId, actor.orgId, clerkRole(actor));
    mockClerkUsers(context, [clerkUserProfile(actor)]);
    const memberships = clerkOrganizationMemberships(actor);
    context.mocks.clerk.users.getOrganizationMembershipList.mockResolvedValue({
      data: memberships,
    });
    context.mocks.clerk.organizations.getOrganizationMembershipList.mockResolvedValue(
      {
        data: memberships,
      },
    );
    return authHeaders(actor);
  }

  return {
    async readBillingStatus(
      actor: ApiTestUser,
    ): Promise<BillingStatusResponse> {
      const client = setupApp({ context, routes: billingStatusRoutes })(
        billingStatusContract,
      );
      const response = await accept(
        client.get({ headers: authenticate(actor) }),
        [200],
      );
      return response.body;
    },

    async completeCheckout(
      actor: ApiTestUser,
      body: { readonly sessionId: string },
      statuses: readonly (200 | 400 | 401 | 403 | 500 | 503)[],
    ) {
      const client = setupApp({ context, routes: billingCheckoutRoutes })(
        billingCheckoutCompletionContract,
      );
      return await accept(
        client.complete({ headers: authenticate(actor), body }),
        statuses,
      );
    },

    async openPortal(actor: ApiTestUser, body: PortalBody) {
      const client = setupApp({ context, routes: billingPortalRoutes })(
        billingPortalContract,
      );
      return await accept(
        client.create({ headers: authenticate(actor), body }),
        [200],
      );
    },

    async updateFeatureSwitches(
      actor: ApiTestUser,
      switches: Readonly<Record<string, boolean>>,
    ) {
      const client = setupApp({ context, routes: featureSwitchesRoutes })(
        featureSwitchesContract,
      );
      return await accept(
        client.update({
          headers: authenticate(actor),
          body: { switches },
        }),
        [200],
      );
    },
  };
}
