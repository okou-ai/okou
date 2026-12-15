import { command } from "ccstate";
import { billingConcurrencySubscriptionContract } from "@okouai/api-contracts/contracts/billing";

import { conflict } from "../../lib/error";
import { organizationAuthContext$ } from "../auth/auth-context";
import { pathParamsOf } from "../context/request";
import {
  cancelConcurrencySubscription$,
  changeConcurrencySubscription$,
  previewConcurrencySubscriptionChange$,
  restoreConcurrencySubscription$,
} from "../services/billing-concurrency-subscription.service";
import { getStripeClient } from "../external/stripe-client";
import {
  revalidateBillingPaymentMethodPreview,
  routeBillingPurchasePreview,
  type BillingPurchasePaymentMethod,
} from "../services/billing-payment-method.service";
import type { RouteEntry } from "../route-entry";
import {
  billingPreviewReturnUrlError,
  statusErrorResponse,
  stripeBillingAdminJsonRoute,
  stripeBillingAdminRoute,
} from "./billing-clerk-rate-limit";

const concurrencySubscriptionRouteOptions = {
  requiredCapability: "billing:write",
  adminMessage: "Only org admins can manage cloud computer subscriptions",
} as const;

const BILLING_CHANGED_ERROR = [
  409,
  "Billing changed while updating your cloud computer subscription. Refresh and try again",
] as const;
const SUBSCRIPTION_NOT_FOUND_ERROR = [
  404,
  "Cloud computer subscription not found",
] as const;

function concurrencySubscriptionChangeError(
  reason:
    | "billing_changed"
    | "not_found"
    | "canceling"
    | "invalid_quantity"
    | "no_change"
    | "pending_update"
    | "plan_ending",
  invalidQuantityMessage: string,
) {
  return statusErrorResponse(reason, {
    billing_changed: BILLING_CHANGED_ERROR,
    not_found: SUBSCRIPTION_NOT_FOUND_ERROR,
    canceling: [
      400,
      "Restore the cloud computer subscription before changing the number of cloud computers",
    ],
    invalid_quantity: [400, invalidQuantityMessage],
    no_change: [400, "Choose a different number of cloud computers"],
    pending_update: [
      409,
      "Complete the pending cloud computer update before changing the number of cloud computers",
    ],
    plan_ending: [
      409,
      "Restore your Plan before reducing the number of cloud computers while a Plan downgrade or cancellation is scheduled.",
    ],
  });
}

function concurrencySubscriptionLifecycleError(
  reason: "billing_changed" | "not_found" | "pending_update" | "plan_ending",
  messages: { readonly pendingUpdate: string; readonly planEnding: string },
) {
  return statusErrorResponse(reason, {
    billing_changed: BILLING_CHANGED_ERROR,
    not_found: SUBSCRIPTION_NOT_FOUND_ERROR,
    pending_update: [409, messages.pendingUpdate],
    plan_ending: [409, messages.planEnding],
  });
}

const cancelConcurrencySubscriptionAuthed$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    const { subscriptionId } = get(
      pathParamsOf(billingConcurrencySubscriptionContract.cancel),
    );
    const result = await set(
      cancelConcurrencySubscription$,
      { orgId: auth.orgId, subscriptionId },
      signal,
    );
    signal.throwIfAborted();

    if (!result.ok) {
      return concurrencySubscriptionLifecycleError(result.reason, {
        pendingUpdate:
          "Complete the pending subscription update before canceling your cloud computer subscription",
        planEnding:
          "Restore your Plan before canceling your cloud computer subscription while a Plan downgrade or cancellation is scheduled.",
      });
    }

    return {
      status: 200 as const,
      body: {
        success: true as const,
        currentPeriodEnd: result.currentPeriodEnd,
      },
    };
  },
);

const restoreConcurrencySubscriptionAuthed$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    const { subscriptionId } = get(
      pathParamsOf(billingConcurrencySubscriptionContract.restore),
    );
    const result = await set(
      restoreConcurrencySubscription$,
      { orgId: auth.orgId, subscriptionId },
      signal,
    );
    signal.throwIfAborted();

    if (!result.ok) {
      return concurrencySubscriptionLifecycleError(result.reason, {
        pendingUpdate:
          "Complete the pending subscription update before restoring your cloud computer subscription",
        planEnding:
          "Restore your Plan to keep your cloud computers active while a Plan downgrade or cancellation is scheduled.",
      });
    }

    return {
      status: 200 as const,
      body: {
        success: true as const,
      },
    };
  },
);

export const billingConcurrencySubscriptionRoutes: readonly RouteEntry[] = [
  stripeBillingAdminJsonRoute(
    billingConcurrencySubscriptionContract.previewChange,
    command(async ({ get, set }, { auth, body }, signal) => {
      const previewEnabled = body.supportsInAppPreview === true;
      const returnUrlError = billingPreviewReturnUrlError(
        previewEnabled,
        body.returnUrl,
      );
      if (returnUrlError) {
        return returnUrlError;
      }
      const { subscriptionId } = get(
        pathParamsOf(billingConcurrencySubscriptionContract.previewChange),
      );
      const result = await set(
        previewConcurrencySubscriptionChange$,
        { orgId: auth.orgId, subscriptionId, quantity: body.quantity },
        signal,
      );
      signal.throwIfAborted();
      if (!result.ok) {
        return concurrencySubscriptionChangeError(
          result.reason,
          "You can add up to 1000 cloud computers",
        );
      }
      if (previewEnabled && body.returnUrl) {
        const route = await routeBillingPurchasePreview(
          {
            stripe: getStripeClient(),
            orgId: auth.orgId,
            customerId: null,
            subscriptionId,
            operation: "concurrency",
            operationId: `${subscriptionId}:${body.quantity}`,
            returnUrl: body.returnUrl,
          },
          signal,
        );
        return {
          status: 200 as const,
          body: {
            ...result.preview,
            ...(route.paymentMethodPreviewToken
              ? { paymentMethodPreviewToken: route.paymentMethodPreviewToken }
              : {}),
          },
        };
      }
      return { status: 200 as const, body: result.preview };
    }),
    concurrencySubscriptionRouteOptions,
  ),
  stripeBillingAdminJsonRoute(
    billingConcurrencySubscriptionContract.confirmChange,
    command(async ({ get, set }, { auth, body }, signal) => {
      const { subscriptionId } = get(
        pathParamsOf(billingConcurrencySubscriptionContract.confirmChange),
      );
      let paymentMethod: BillingPurchasePaymentMethod | undefined;
      if (body.paymentMethodPreviewToken) {
        const revalidated = await revalidateBillingPaymentMethodPreview(
          {
            stripe: getStripeClient(),
            orgId: auth.orgId,
            operation: "concurrency",
            operationId: `${subscriptionId}:${body.quantity}`,
            subscriptionId,
            token: body.paymentMethodPreviewToken,
          },
          signal,
        );
        if (revalidated.kind === "invalid_preview") {
          return conflict("Cloud computer change preview is no longer valid");
        }
        paymentMethod = revalidated.paymentMethod;
      }
      const result = await set(
        changeConcurrencySubscription$,
        {
          orgId: auth.orgId,
          subscriptionId,
          quantity: body.quantity,
          paymentMethod,
        },
        signal,
      );
      signal.throwIfAborted();
      if (!result.ok) {
        return concurrencySubscriptionChangeError(
          result.reason,
          "Choose between 1 and 1000 cloud computers",
        );
      }
      return { status: 200 as const, body: result.response };
    }),
    concurrencySubscriptionRouteOptions,
  ),
  {
    route: billingConcurrencySubscriptionContract.cancel,
    handler: stripeBillingAdminRoute(
      cancelConcurrencySubscriptionAuthed$,
      concurrencySubscriptionRouteOptions,
    ),
  },
  {
    route: billingConcurrencySubscriptionContract.restore,
    handler: stripeBillingAdminRoute(
      restoreConcurrencySubscriptionAuthed$,
      concurrencySubscriptionRouteOptions,
    ),
  },
];
