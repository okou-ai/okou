import { object, string, number, literal } from "zod";
import { isFeatureEnabled } from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { createUserFeatureSwitchContext } from "../services/feature-switches.service";
import { resolvePurchasePromotion } from "../services/stripe-billing-helpers";
import { settle } from "../utils";
import { command } from "ccstate";
import {
  type ConcurrencySubscriptionChangePreviewResponse,
  billingConcurrencyCheckoutContract,
} from "@okouai/api-contracts/contracts/billing";

import { billingRedirectAllowed } from "../../lib/billing-redirect";
import { badRequestMessage, conflict } from "../../lib/error";
import { nowDate } from "../../lib/time";
import { organizationAuthContext$ } from "../auth/auth-context";
import { db$ } from "../external/db";
import { loadOrgPlanCapabilities$ } from "../services/org-plan-entitlement-read.service";
import {
  activeConcurrencyPriceId,
  selectActiveConcurrencySubscriptions,
  type ActiveConcurrencySubscription,
} from "../services/org-concurrency-entitlements.service";
import {
  previewInitialConcurrencyPurchase$,
  orgPlanSubscriptionId$,
  startConcurrencyPurchase$,
} from "../services/billing-checkout.service";
import {
  previewStripeConcurrencySubscriptionChange$,
  previewConcurrencySubscriptionChange$,
} from "../services/billing-concurrency-subscription.service";
import {
  createBillingPreviewToken,
  parseBillingPreviewToken,
  parseBillingPaymentMethodPreviewToken,
} from "../services/billing-purchase-preview-token.service";
import {
  revalidateBillingPaymentMethodPreview,
  routeBillingPurchasePreview,
  type BillingPurchasePaymentMethod,
} from "../services/billing-payment-method.service";
import { getStripeClient, stripeErrorInfo } from "../external/stripe-client";
import type { RouteEntry } from "../route-entry";
import {
  billingPreviewReturnUrlError,
  stripeBillingAdminJsonRoute,
} from "./billing-clerk-rate-limit";

type ConcurrencyPurchaseTarget =
  | {
      readonly ok: true;
      readonly priceId: string;
      readonly existingSubscription: ActiveConcurrencySubscription | undefined;
    }
  | { readonly ok: false; readonly message: string };

const loadConcurrencyPurchaseTarget$ = command(
  async (
    { get, set },
    orgId: string,
    signal: AbortSignal,
  ): Promise<ConcurrencyPurchaseTarget> => {
    const capabilities = await set(loadOrgPlanCapabilities$, orgId, signal);
    signal.throwIfAborted();
    if (capabilities?.canBuyConcurrency !== true) {
      return {
        ok: false,
        message:
          "Additional cloud computers are only available for Team workspaces",
      };
    }
    const priceId = activeConcurrencyPriceId();
    if (!priceId) {
      return { ok: false, message: "Cloud computer price not configured" };
    }
    const rows = await selectActiveConcurrencySubscriptions(
      get(db$),
      orgId,
      nowDate(),
    );
    signal.throwIfAborted();
    const subscriptions = rows.filter((row) => {
      return row.quantity > 0;
    });
    const existingSubscription = subscriptions.find((subscription) => {
      return !subscription.cancelAtPeriodEnd;
    });
    if (!existingSubscription && subscriptions.length > 0) {
      return {
        ok: false,
        message:
          "Restore the existing cloud computer subscription before adding more cloud computers",
      };
    }
    return { ok: true, priceId, existingSubscription };
  },
);

type ReadyConcurrencyPurchaseTarget = Extract<
  ConcurrencyPurchaseTarget,
  { readonly ok: true }
>;

const loadConcurrencyPaymentPreview$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly target: ReadyConcurrencyPurchaseTarget;
      readonly quantity: number;
      readonly supportsInAppPreview: boolean;
      readonly returnUrl: string | undefined;
    },
    signal: AbortSignal,
  ): Promise<
    | { readonly kind: "missing_subscription" }
    | {
        readonly kind: "ready";
        readonly paymentMethodPreviewToken?: string;
      }
  > => {
    const subscriptionId =
      args.target.existingSubscription?.id ??
      (await set(orgPlanSubscriptionId$, args.orgId, signal));
    signal.throwIfAborted();
    if (!subscriptionId) {
      return { kind: "missing_subscription" };
    }
    if (!args.supportsInAppPreview || !args.returnUrl) {
      return { kind: "ready" };
    }
    const targetQuantity = args.target.existingSubscription
      ? args.target.existingSubscription.quantity + args.quantity
      : args.quantity;
    const route = await routeBillingPurchasePreview(
      {
        stripe: getStripeClient(),
        orgId: args.orgId,
        customerId: null,
        subscriptionId,
        operation: "concurrency",
        operationId: `${subscriptionId}:${targetQuantity}`,
        returnUrl: args.returnUrl,
      },
      signal,
    );
    return {
      kind: "ready",
      ...(route.paymentMethodPreviewToken
        ? { paymentMethodPreviewToken: route.paymentMethodPreviewToken }
        : {}),
    };
  },
);

function concurrencyCheckoutErrorResponse(
  reason:
    | "invalid_quantity"
    | "missing_plan_subscription"
    | "not_found"
    | "canceling"
    | "no_change"
    | "pending_update"
    | "plan_ending",
) {
  switch (reason) {
    case "invalid_quantity": {
      return badRequestMessage("You can add up to 1000 cloud computers");
    }
    case "missing_plan_subscription":
    case "not_found": {
      return badRequestMessage(
        "An active Plan subscription is required to add cloud computers",
      );
    }
    case "canceling": {
      return badRequestMessage(
        "Restore the cloud computer subscription before adding more cloud computers",
      );
    }
    case "no_change": {
      return badRequestMessage("Choose a different number of cloud computers");
    }
    case "pending_update": {
      return conflict(
        "Complete the pending cloud computer update before adding cloud computers",
      );
    }
    case "plan_ending": {
      return conflict(
        "Your Plan is scheduled to end before this cloud computer change can take effect. Restore your Plan first, then try again.",
      );
    }
  }
}

const revalidateConcurrencyPaymentPreview$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly target: ReadyConcurrencyPurchaseTarget;
      readonly quantity: number;
      readonly paymentMethodPreviewToken: string;
    },
    signal: AbortSignal,
  ) => {
    const subscriptionId =
      args.target.existingSubscription?.id ??
      (await set(orgPlanSubscriptionId$, args.orgId, signal));
    signal.throwIfAborted();
    if (!subscriptionId) {
      return { kind: "invalid_preview" as const };
    }
    const targetQuantity = args.target.existingSubscription
      ? args.target.existingSubscription.quantity + args.quantity
      : args.quantity;
    return await revalidateBillingPaymentMethodPreview(
      {
        stripe: getStripeClient(),
        orgId: args.orgId,
        operation: "concurrency",
        operationId: `${subscriptionId}:${targetQuantity}`,
        subscriptionId,
        token: args.paymentMethodPreviewToken,
      },
      signal,
    );
  },
);

const features$ = createUserFeatureSwitchContext(organizationAuthContext$);

// Wrap the saved-card proof so older servers reject a discounted checkout.
// The original proof still binds org, customer, card, subscription, target and expiry.
const quoteSchema = object({
  version: literal(2),
  baseToken: string(),
  priceId: string(),
  quantity: number(),
  prorationTimestamp: number(),
  code: string().optional(),
  promotionId: string().optional(),
  subtotalCents: number().optional(),
  discountCents: number(),
  currency: string(),
  immediateAmountCents: number(),
  nextRecurringAmountCents: number(),
});

function slotDiscount(preview: ConcurrencySubscriptionChangePreviewResponse) {
  return (
    preview.appliedDiscounts?.reduce((sum, discount) => {
      return sum + discount.amountCents;
    }, 0) ?? 0
  );
}
function applicableSlotDiscount(
  preview: ConcurrencySubscriptionChangePreviewResponse,
  discountCents: number,
) {
  return (
    preview.promotionCodesEnabled &&
    discountCents > 0 &&
    preview.subtotalCents !== undefined
  );
}
function hasScheduledChange(target: ReadyConcurrencyPurchaseTarget) {
  const scheduled = target.existingSubscription?.scheduledQuantity;
  return scheduled !== undefined && scheduled !== null;
}
const quoteConcurrency$ = command(
  async (
    { set },
    args: {
      readonly target: ReadyConcurrencyPurchaseTarget;
      readonly baseToken: string;
      readonly quantity: number;
      readonly prorationTimestamp: number;
      readonly code?: string;
    },
    signal: AbortSignal,
  ) => {
    const payment = parseBillingPaymentMethodPreviewToken(args.baseToken);
    if (!payment || hasScheduledChange(args.target)) {
      return null;
    }
    const promotion = args.code
      ? await resolvePurchasePromotion(
          getStripeClient(),
          payment.customerId,
          args.code,
        )
      : null;
    if (args.code && !promotion) {
      return null;
    }
    const currentQuantity = args.target.existingSubscription?.quantity ?? 0;
    const quote = {
      subscriptionId: payment.subscriptionId,
      currentQuantity,
      prorationTimestamp: args.prorationTimestamp,
      promotionId: promotion?.id,
    };
    const result = await settle(
      set(
        previewStripeConcurrencySubscriptionChange$,
        {
          orgId: payment.orgId,
          subscriptionId: payment.subscriptionId,
          priceId: args.target.priceId,
          quantity: currentQuantity + args.quantity,
          mode: "absolute",
          hasScheduledConcurrencyChange: false,
          quote,
        },
        signal,
      ),
      signal,
    );
    if (!result.ok) {
      if (
        promotion &&
        stripeErrorInfo(result.error)?.type === "StripeInvalidRequestError"
      ) {
        return null;
      }
      throw result.error;
    }
    if (!result.value.ok) {
      return null;
    }
    const preview = result.value.preview;
    const { currency, immediateAmountCents, nextRecurringAmountCents } =
      preview;
    const discountCents = slotDiscount(preview);
    const subtotalCents = preview.subtotalCents;
    if (promotion && !applicableSlotDiscount(preview, discountCents)) {
      return null;
    }
    const paymentMethodPreviewToken = createBillingPreviewToken({
      version: 2,
      baseToken: args.baseToken,
      priceId: args.target.priceId,
      quantity: args.quantity,
      prorationTimestamp: args.prorationTimestamp,
      code: promotion?.code,
      promotionId: quote.promotionId,
      subtotalCents,
      discountCents,
      currency,
      immediateAmountCents,
      nextRecurringAmountCents,
    });
    return {
      quote,
      body: {
        ...preview,
        paymentMethodPreviewToken,
        ...(promotion && subtotalCents !== undefined
          ? {
              appliedDiscounts: undefined,
              promotion: {
                code: promotion.code,
                percentOff: promotion.percentOff,
                duration: promotion.duration,
                months: promotion.months,
                subtotalCents,
                discountCents,
              },
            }
          : {}),
      },
    };
  },
);

const previewQuotedSlots$ = command(
  async (
    { get, set },
    args: {
      readonly target: ReadyConcurrencyPurchaseTarget;
      readonly quantity: number;
      readonly promotionCode?: string;
      readonly baseToken?: string;
    },
    signal: AbortSignal,
  ) => {
    const { promotionCode, quantity, target, baseToken } = args;
    if (
      baseToken &&
      !hasScheduledChange(target) &&
      isFeatureEnabled(
        FeatureSwitchKey.SubscriptionPromotionCodes,
        await get(features$),
      )
    ) {
      const priced = await set(
        quoteConcurrency$,
        {
          target,
          baseToken,
          quantity,
          prorationTimestamp: Math.floor(nowDate().getTime() / 1000),
          code: promotionCode,
        },
        signal,
      );
      if (priced) {
        return { status: 200 as const, body: priced.body };
      }
    }
    if (promotionCode) {
      return badRequestMessage(
        "Promotion code does not apply to these cloud computers",
      );
    }

    return null;
  },
);

const concurrencyCheckoutRouteOptions = {
  requiredCapability: "billing:write",
  adminMessage: "Only org admins can add cloud computers",
} as const;

const verifySlotPurchase$ = command(
  async (
    { get, set },
    {
      orgId,
      target,
      quantity,
      paymentMethodPreviewToken,
    }: {
      readonly orgId: string;
      readonly target: ReadyConcurrencyPurchaseTarget;
      readonly quantity: number;
      readonly paymentMethodPreviewToken?: string;
    },
    signal: AbortSignal,
  ) => {
    let paymentMethod: BillingPurchasePaymentMethod | undefined;
    const signed = paymentMethodPreviewToken
      ? parseBillingPreviewToken(paymentMethodPreviewToken, quoteSchema)
      : null;
    if (paymentMethodPreviewToken) {
      const revalidated = await set(
        revalidateConcurrencyPaymentPreview$,
        {
          orgId,
          target,
          quantity,
          paymentMethodPreviewToken:
            signed?.baseToken ?? paymentMethodPreviewToken,
        },
        signal,
      );
      if (revalidated.kind === "invalid_preview") {
        return null;
      }
      paymentMethod = revalidated.paymentMethod;
    }

    const priced =
      signed &&
      paymentMethod &&
      isFeatureEnabled(
        FeatureSwitchKey.SubscriptionPromotionCodes,
        await get(features$),
      )
        ? await set(
            quoteConcurrency$,
            {
              target,
              quantity,
              baseToken: signed.baseToken,
              prorationTimestamp: signed.prorationTimestamp,
              code: signed.code,
            },
            signal,
          )
        : null;
    if (
      signed &&
      (!priced ||
        priced.body.paymentMethodPreviewToken !== paymentMethodPreviewToken)
    ) {
      return null;
    }
    return { priced, paymentMethod };
  },
);

export const billingConcurrencyCheckoutRoutes: readonly RouteEntry[] = [
  stripeBillingAdminJsonRoute(
    billingConcurrencyCheckoutContract.preview,
    command(async ({ set }, { auth, body }, signal) => {
      const previewEnabled = body.supportsInAppPreview === true;
      const returnUrlError = billingPreviewReturnUrlError(
        previewEnabled,
        body.returnUrl,
      );
      if (returnUrlError) {
        return returnUrlError;
      }

      const target = await set(
        loadConcurrencyPurchaseTarget$,
        auth.orgId,
        signal,
      );
      if (!target.ok) {
        return badRequestMessage(target.message);
      }

      const paymentPreview = await set(
        loadConcurrencyPaymentPreview$,
        {
          orgId: auth.orgId,
          target,
          quantity: body.quantity,
          supportsInAppPreview: previewEnabled,
          returnUrl: body.returnUrl,
        },
        signal,
      );
      if (paymentPreview.kind === "missing_subscription") {
        return badRequestMessage(
          "An active Plan subscription is required to add cloud computers",
        );
      }

      const promoted = await set(
        previewQuotedSlots$,
        {
          target,
          baseToken: paymentPreview.paymentMethodPreviewToken,
          quantity: body.quantity,
          promotionCode: body.promotionCode,
        },
        signal,
      );
      if (promoted) {
        return promoted;
      }
      const result = target.existingSubscription
        ? await set(
            previewConcurrencySubscriptionChange$,
            {
              orgId: auth.orgId,
              subscriptionId: target.existingSubscription.id,
              quantity: target.existingSubscription.quantity + body.quantity,
            },
            signal,
          )
        : await set(
            previewInitialConcurrencyPurchase$,
            {
              orgId: auth.orgId,
              priceId: target.priceId,
              quantity: body.quantity,
            },
            signal,
          );
      signal.throwIfAborted();
      if (!result.ok) {
        return concurrencyCheckoutErrorResponse(result.reason);
      }

      return {
        status: 200 as const,
        body: {
          ...result.preview,
          ...(paymentPreview.paymentMethodPreviewToken
            ? {
                paymentMethodPreviewToken:
                  paymentPreview.paymentMethodPreviewToken,
              }
            : {}),
        },
      };
    }),
    concurrencyCheckoutRouteOptions,
  ),
  stripeBillingAdminJsonRoute(
    billingConcurrencyCheckoutContract.create,
    command(async ({ set }, { auth, body }, signal) => {
      const { quantity, paymentMethodPreviewToken, successUrl, cancelUrl } =
        body;
      if (
        !billingRedirectAllowed(successUrl) ||
        !billingRedirectAllowed(cancelUrl)
      ) {
        return badRequestMessage(
          "successUrl and cancelUrl must match the platform origin",
        );
      }

      const target = await set(
        loadConcurrencyPurchaseTarget$,
        auth.orgId,
        signal,
      );
      if (!target.ok) {
        return badRequestMessage(target.message);
      }

      const verified = await set(
        verifySlotPurchase$,
        { orgId: auth.orgId, target, quantity, paymentMethodPreviewToken },
        signal,
      );
      if (!verified) {
        return conflict("Cloud computer purchase preview is no longer valid");
      }
      const { priced, paymentMethod } = verified;
      const purchase = await set(
        startConcurrencyPurchase$,
        {
          orgId: auth.orgId,
          quantity: priced?.body.targetQuantity ?? quantity,
          quote: priced?.quote,
          priceId: target.priceId,
          hasScheduledConcurrencyChange: hasScheduledChange(target),
          successUrl,
          paymentMethod,
        },
        signal,
      );
      signal.throwIfAborted();
      if (!purchase.ok) {
        return concurrencyCheckoutErrorResponse(purchase.reason);
      }

      return { status: 200 as const, body: { url: purchase.url } };
    }),
    concurrencyCheckoutRouteOptions,
  ),
];
