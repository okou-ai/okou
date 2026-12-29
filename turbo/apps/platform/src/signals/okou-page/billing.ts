import {
  attributeBillingReturnUrl,
  billingCheckoutAttribution$,
  billingEntryAttribution$,
  clearBillingReturnAttribution,
  readBillingReturnAttribution,
  recordBillingEntry$,
  type BillingCheckoutAttribution,
} from "../billing-attribution.ts";
import {
  billingStatusContract,
  billingAutoRechargeContract,
  billingConcurrencyCheckoutContract,
  billingConcurrencySubscriptionContract,
  billingCreditCheckoutContract,
  billingDowngradeContract,
  billingInvoicesContract,
  billingPortalContract,
  billingRestoreContract,
  billingUsagePackCatalogContract,
  billingUsagePackCheckoutContract,
  billingUsagePackCreditsContract,
  billingUsagePackManagementContract,
  billingUsagePackMigrationContract,
} from "@okouai/api-contracts/client/billing";
import type {
  ConcurrencySubscriptionChangePreviewResponse,
  CreditCheckoutRequest,
  CreditPurchasePreviewResponse,
  MemberUsagePack,
  UsagePackCheckoutRequest,
  UsagePackMigrationStateResponse,
  UsagePackPurchasePreviewResponse,
} from "@okouai/api-contracts/contracts/billing";
import { isOrgTier, type OrgTier } from "@okouai/api-contracts/contracts/orgs";
import { toast } from "@okouai/ui/components/ui/sonner";
import { command, computed, state } from "ccstate";
import { i18n } from "../../i18n/index.ts";
import { accept } from "../../lib/accept.ts";
import { apiClient$ } from "../api-client.ts";
import { authenticatedSessionKey$ } from "../auth.ts";
import { capturePresentationCheckoutReturn$ } from "./presentation-checkout-return.ts";
import { completePaidCheckout$ } from "../bootstrap/paid-checkout.ts";
import {
  markBillingCheckoutStarted$,
  markBillingPurchaseCompleted$,
  requestBillingFeedback$,
} from "../billing-feedback-flow.ts";
import { captureBillingFunnelEvent } from "../../lib/posthog.ts";
import {
  capturePaidOnboardingCheckoutCreated$,
  capturePaidOnboardingRedirectToStripe$,
} from "../bootstrap/paid-funnel-telemetry.ts";
import { refreshOrgMembers$ } from "../external/org-members.ts";
import { invalidateUserModels$ } from "../external/user-models.ts";
import { monthDayYearFormat$ } from "../locale-formatters.ts";
import { isOrgAdmin$, refreshOrg$ } from "../org.ts";
import { setAblyLoop$ } from "../realtime.ts";
import { replaceSearchParams$, searchParams$ } from "../route.ts";
import { reloadUsageRecords$ } from "./settings/personal-usage-record.ts";
import {
  setUsagePackMigrationPreview$,
  setUsagePackSubscriptionChangePreview$,
  usagePackMigrationPreview$,
  usagePackSubscriptionChangePreview$,
  type MemberUsagePackOption,
} from "./settings/usage-pack-pricing-state.ts";

// ---------------------------------------------------------------------------
// Types
// ---------------------------------------------------------------------------

export type BillingTier = OrgTier;
type DowngradeTargetTier = "limited-free-1" | "pro";
export type CreditCheckoutSelection =
  | { readonly credits: number; readonly customAmount?: false }
  | { readonly credits: number; readonly customAmount: true };
type CreditPurchaseOrigin = "billing" | "chat" | "sidebar" | "pwa_me";
type ConcurrencyPurchaseOrigin = "billing" | "queue";
export type ConcurrencyChangeMode = "quantity" | "cancel";

// Hosted payment return URLs name the pending plan change. The value moves
// into memory on arrival so a later billing refresh can still confirm it.
const BILLING_PENDING_PARAM = "billing_pending";
const RESTORE_PENDING_VALUE = "restore";
const DOWNGRADE_PENDING_PREFIX = "downgrade-";
type PendingBillingPayment = "restore" | DowngradeTargetTier;
const pendingBillingPayment$ = state<PendingBillingPayment | null>(null);
export const CONCURRENCY_SUBSCRIPTION_QUANTITY_MIN = 1;
export const CONCURRENCY_SUBSCRIPTION_QUANTITY_MAX = 1000;

function formatEffectiveDate(
  effectiveDate: string | null,
  dateFormat: Intl.DateTimeFormat,
): string | null {
  if (!effectiveDate) {
    return null;
  }

  const date = new Date(effectiveDate);
  if (Number.isNaN(date.getTime())) {
    return null;
  }

  return dateFormat.format(date);
}

export function apiTierToBillingTier(tier: string | undefined): BillingTier {
  return isOrgTier(tier) ? tier : "limited-free-1";
}

function openExternalUrl(url: string, newTab = false): void {
  if (newTab) {
    window.open(url, "_blank");
  } else {
    window.location.href = url;
  }
}

export function paymentActionRedirectUrl(
  body:
    | {
        readonly status: string;
        readonly hostedInvoiceUrl: string | null;
      }
    | { readonly status: "checkout_required"; readonly checkoutUrl: string },
): string {
  if ("checkoutUrl" in body) {
    return body.checkoutUrl;
  }
  if (!body.hostedInvoiceUrl) {
    throw new Error("Pending usage pack invoice has no hosted payment URL");
  }
  return body.hostedInvoiceUrl;
}

function downgradeSuccessToastMessage(
  targetTier: DowngradeTargetTier,
  effectiveDateValue: string | null,
  dateFormat: Intl.DateTimeFormat,
): string {
  const effectiveDate = formatEffectiveDate(effectiveDateValue, dateFormat);
  if (targetTier === "limited-free-1") {
    return effectiveDate
      ? i18n.t(
          ($) => {
            return $.billing.toasts.cancellationScheduledDate;
          },
          { date: effectiveDate },
        )
      : i18n.t(($) => {
          return $.billing.toasts.cancellationScheduledPeriod;
        });
  }

  return effectiveDate
    ? i18n.t(
        ($) => {
          return $.billing.toasts.downgradeScheduledDate;
        },
        { date: effectiveDate },
      )
    : i18n.t(($) => {
        return $.billing.toasts.downgradeScheduledPeriod;
      });
}

// ---------------------------------------------------------------------------
// State
// ---------------------------------------------------------------------------

const billingReload$ = state(0);
const accountMenuUsagePackCreditsReload$ = state(0);
const usagePackManagementReload$ = state(0);
const usagePackMigrationReload$ = state(0);
const internalDowngradeDialogOpen$ = state(false);
const internalRestoreDialogOpen$ = state(false);
export interface AutoRechargeDraft {
  readonly enabled?: boolean;
  readonly threshold?: string;
  readonly amount?: string;
}

function createAutoRechargeEditor() {
  const draft$ = state<AutoRechargeDraft>({});
  return {
    draft$: computed((get) => {
      return get(draft$);
    }),
    update$: command(({ set }, patch: Partial<AutoRechargeDraft>) => {
      set(draft$, (current) => {
        return { ...current, ...patch };
      });
    }),
    discard$: command(({ set }) => {
      set(draft$, {});
    }),
  };
}

const autoRechargeEditor$ = computed((get) => {
  get(authenticatedSessionKey$);
  return createAutoRechargeEditor();
});
const internalConcurrencySubscriptionQuantity$ = state<number | null>(null);
const purchaseDialog$ = state<object | null>(null);

interface ConcurrencySubscriptionConfirmDialogState {
  readonly action: "change" | "restore";
  readonly subscriptionId: string;
  readonly currentQuantity: number;
  readonly canReduce: boolean;
  readonly changeMode: ConcurrencyChangeMode;
  readonly targetQuantity: number | null;
  readonly preview: ConcurrencySubscriptionChangePreviewResponse | null;
}

export interface PromotionEditorState {
  readonly code: string;
  readonly status: "editing" | "invalid" | "failed" | "expired";
}

export type BillingPromotionTarget =
  "subscription" | "planChange" | "concurrency" | "credits";

interface ConcurrencyPurchaseConfirmDialogState {
  readonly editor?: PromotionEditorState;
  readonly returnUrl: string;
  readonly attribution: BillingCheckoutAttribution;
  readonly action: "purchase";
  readonly newTab: boolean;
  readonly origin: ConcurrencyPurchaseOrigin;
  readonly quantity: number;
  readonly preview: ConcurrencySubscriptionChangePreviewResponse;
}

export type ConcurrencyConfirmDialogState =
  | ConcurrencyPurchaseConfirmDialogState
  | ConcurrencySubscriptionConfirmDialogState;

interface CreditPurchasePreviewState {
  readonly editor?: PromotionEditorState;
  readonly request: CreditCheckoutRequest;
  readonly attribution: BillingCheckoutAttribution;
  readonly origin: CreditPurchaseOrigin;
  readonly preview: CreditPurchasePreviewResponse;
}

const internalConcurrencyConfirmDialog$ =
  state<ConcurrencyConfirmDialogState | null>(null);
const internalCreditPurchasePreview$ = state<CreditPurchasePreviewState | null>(
  null,
);
interface SubscriptionPurchasePreviewState {
  readonly editor?: PromotionEditorState;
  readonly attribution: BillingCheckoutAttribution;
  readonly purchaseType: "usage_pack";
  readonly preview: UsagePackPurchasePreviewResponse;
  readonly request: UsagePackCheckoutRequest;
  readonly newTab: boolean;
}
const internalSubscriptionPurchasePreview$ =
  state<SubscriptionPurchasePreviewState | null>(null);

// ---------------------------------------------------------------------------
// Selectors
// ---------------------------------------------------------------------------

export const downgradeDialogOpen$ = computed((get) => {
  return get(internalDowngradeDialogOpen$);
});
export const restoreDialogOpen$ = computed((get) => {
  return get(internalRestoreDialogOpen$);
});
export const concurrencySubscriptionQuantity$ = computed((get) => {
  return get(internalConcurrencySubscriptionQuantity$);
});
export const concurrencyPurchaseDialogOpen$ = computed((get) => {
  return get(purchaseDialog$) !== null;
});
export const concurrencyConfirmDialog$ = computed((get) => {
  return get(internalConcurrencyConfirmDialog$);
});
export const creditPurchasePreview$ = computed((get) => {
  return get(internalCreditPurchasePreview$);
});
export const creditPurchaseOrigin$ = computed((get) => {
  return get(internalCreditPurchasePreview$)?.origin ?? null;
});
export const subscriptionPurchasePreview$ = computed((get) => {
  return get(internalSubscriptionPurchasePreview$);
});
export const setConcurrencySubscriptionQuantity$ = command(
  ({ set }, value: number | null) => {
    if (value === null) {
      set(internalConcurrencySubscriptionQuantity$, null);
      return;
    }
    set(
      internalConcurrencySubscriptionQuantity$,
      Math.min(
        CONCURRENCY_SUBSCRIPTION_QUANTITY_MAX,
        Math.max(CONCURRENCY_SUBSCRIPTION_QUANTITY_MIN, value),
      ),
    );
  },
);
export const openConcurrencyPurchaseDialog$ = command(({ set }) => {
  set(
    internalConcurrencySubscriptionQuantity$,
    CONCURRENCY_SUBSCRIPTION_QUANTITY_MIN,
  );
  set(purchaseDialog$, {});
});
export const closeConcurrencyPurchaseDialog$ = command(({ set }) => {
  set(purchaseDialog$, null);
});
export const openConcurrencyConfirmDialog$ = command(
  (
    { set },
    args: {
      readonly action: "change" | "restore";
      readonly subscriptionId: string;
      readonly currentQuantity: number;
      readonly canReduce: boolean;
    },
  ) => {
    set(recordBillingEntry$, "billing_concurrency");
    set(internalConcurrencyConfirmDialog$, {
      action: args.action,
      subscriptionId: args.subscriptionId,
      currentQuantity: args.currentQuantity,
      canReduce: args.action === "change" && args.canReduce,
      changeMode: "quantity",
      targetQuantity: args.action === "change" ? args.currentQuantity : null,
      preview: null,
    });
  },
);
export const closeConcurrencyConfirmDialog$ = command(({ set }) => {
  set(internalConcurrencyConfirmDialog$, null);
});
export const closeCreditPurchasePreview$ = command(({ set }) => {
  set(internalCreditPurchasePreview$, null);
});
export const closeSubscriptionPurchasePreview$ = command(({ set }) => {
  set(internalSubscriptionPurchasePreview$, null);
});
export const setConcurrencyChangeMode$ = command(
  ({ set }, mode: ConcurrencyChangeMode) => {
    set(internalConcurrencyConfirmDialog$, (dialog) => {
      if (!dialog || dialog.action !== "change") {
        return dialog;
      }
      return { ...dialog, changeMode: mode, preview: null };
    });
  },
);
export const setConcurrencyTargetQuantity$ = command(
  ({ set }, quantity: number | null) => {
    set(internalConcurrencyConfirmDialog$, (dialog) => {
      if (!dialog || dialog.action !== "change") {
        return dialog;
      }
      return { ...dialog, targetQuantity: quantity, preview: null };
    });
  },
);

const billingStatusRevision$ = state(0);
export const invalidateBillingStatus$ = command(({ set }) => {
  set(billingStatusRevision$, (revision) => {
    return revision + 1;
  });
});
export const billingStatusAsync$ = computed(async (get) => {
  get(billingStatusRevision$);
  const result = await accept(
    get(apiClient$)(billingStatusContract).get(),
    [200],
  );
  return result.body;
});

export const isFreeBillingPlan$ = computed(async (get) => {
  if (!get(authenticatedSessionKey$)) {
    return false;
  }
  const billing = await get(billingStatusAsync$);
  return billing.tier === "limited-free-1";
});

export const usagePackCreditsAsync$ = computed(async (get) => {
  get(billingReload$);
  get(accountMenuUsagePackCreditsReload$);
  const client = get(apiClient$)(billingUsagePackCreditsContract);
  const result = await accept(client.get(), [200]);
  return result.body;
});

export const usagePackCatalogResponse$ = computed(async (get) => {
  get(usagePackManagementReload$);
  const createClient = get(apiClient$);
  const client = createClient(billingUsagePackCatalogContract);
  const result = await accept(client.get(), [200]);
  return result.body;
});

export const memberUsagePackOptionsAsync$ = computed(
  async (get): Promise<readonly MemberUsagePackOption[]> => {
    const catalog = await get(usagePackCatalogResponse$);
    return [
      {
        usagePackUsd: 0,
        priceUsd: 0,
        purchasedCredits: 0,
        bonusCredits: 0,
        totalCredits: 0,
      },
      ...catalog.usagePacks,
    ];
  },
);

export const usagePackManagementAsync$ = computed(async (get) => {
  get(billingReload$);
  get(usagePackManagementReload$);
  const createClient = get(apiClient$);
  const client = createClient(billingUsagePackManagementContract);
  const result = await accept(client.get(), [200, 404]);
  return result.status === 200 ? result.body : null;
});

export const usagePackMigrationAsync$ = computed(
  async (get): Promise<UsagePackMigrationStateResponse | null> => {
    get(usagePackMigrationReload$);
    const createClient = get(apiClient$);
    const client = createClient(billingUsagePackMigrationContract);
    const result = await accept(client.get(), [200, 403, 404, 409]);
    return result.status === 200 ? result.body : null;
  },
);

// ---------------------------------------------------------------------------
// Commands
// ---------------------------------------------------------------------------

const bumpBillingReload$ = command(({ set }) => {
  set(invalidateBillingStatus$);
  set(billingReload$, (x) => {
    return x + 1;
  });
});

/** Force a refetch of billing status (e.g. after onboarding creates the org row). */
export const reloadBillingStatus$ = command(({ set }) => {
  set(invalidateUserModels$);
  set(refreshOrg$);
  set(bumpBillingReload$);
});

export const reloadAccountMenuCreditBalances$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    signal.throwIfAborted();
    const isAdmin = await get(isOrgAdmin$);
    signal.throwIfAborted();
    if (isAdmin) {
      set(invalidateBillingStatus$);
    }
    set(accountMenuUsagePackCreditsReload$, (value) => {
      return value + 1;
    });
  },
);

export const reloadUsagePackManagement$ = command(({ set }) => {
  set(usagePackManagementReload$, (value) => {
    return value + 1;
  });
});

const reloadUsagePackMigration$ = command(({ set }) => {
  set(usagePackMigrationReload$, (value) => {
    return value + 1;
  });
});

const reconcilePendingBillingPayment$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    if (!get(pendingBillingPayment$)) {
      return;
    }

    const status = await get(billingStatusAsync$);
    signal.throwIfAborted();
    const pending = get(pendingBillingPayment$);
    if (!pending) {
      return;
    }
    if (pending === "restore") {
      const tier = apiTierToBillingTier(status.tier);
      if (
        status.hasSubscription &&
        (tier === "pro" || tier === "team") &&
        !status.cancelAtPeriodEnd &&
        status.scheduledChange === null
      ) {
        set(pendingBillingPayment$, null);
        toast.success(
          i18n.t(($) => {
            return $.billing.toasts.planRestored;
          }),
        );
      }
      return;
    }

    const scheduledChange = status.scheduledChange;
    const scheduled =
      pending === "pro"
        ? scheduledChange?.type === "downgrade" &&
          scheduledChange.targetTier === "pro"
        : scheduledChange?.type === "cancel" || status.cancelAtPeriodEnd;
    if (!scheduled) {
      return;
    }

    set(pendingBillingPayment$, null);
    toast.success(
      downgradeSuccessToastMessage(
        pending,
        scheduledChange?.effectiveDate ?? status.currentPeriodEnd,
        get(monthDayYearFormat$),
      ),
    );
  },
);

function returnUrlWithPendingPayment(pending: string): string {
  const url = new URL(window.location.href);
  url.searchParams.set(BILLING_PENDING_PARAM, pending);
  return url.toString();
}

const adoptPendingBillingPayment$ = command(({ get, set }) => {
  const searchParams = new URLSearchParams(get(searchParams$));
  const pending = searchParams.get(BILLING_PENDING_PARAM);
  if (pending === null) {
    return;
  }

  if (pending === RESTORE_PENDING_VALUE) {
    set(pendingBillingPayment$, "restore");
  } else if (pending.startsWith(DOWNGRADE_PENDING_PREFIX)) {
    const targetTier = pending.slice(DOWNGRADE_PENDING_PREFIX.length);
    if (targetTier === "pro" || targetTier === "limited-free-1") {
      set(pendingBillingPayment$, targetTier);
    }
  }
  searchParams.delete(BILLING_PENDING_PARAM);
  set(replaceSearchParams$, searchParams);
});

const captureBillingRedirect$ = command(
  (
    { set },
    params: URLSearchParams,
    attribution?: BillingCheckoutAttribution,
  ) => {
    const billing = params.get("billing");
    const credits = params.get("credits");
    const concurrency = params.get("concurrency");
    if ([billing, credits, concurrency].includes("canceled")) {
      captureBillingFunnelEvent("billing_checkout_canceled", {
        ...attribution,
      });
      set(requestBillingFeedback$);
    } else if (
      billing === "pro" ||
      billing === "team" ||
      credits === "purchased"
    ) {
      set(markBillingPurchaseCompleted$);
    }
    if (
      credits === "purchased" ||
      concurrency === "purchased" ||
      (!billing && !credits && !concurrency)
    ) {
      // A return URL alone does not verify payment settlement.
      captureBillingFunnelEvent("billing_checkout_returned", {
        ...attribution,
      });
    }
  },
);

export const handleBillingRedirect$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    set(adoptPendingBillingPayment$);
    await set(reconcilePendingBillingPayment$, signal);

    const searchParams = new URLSearchParams(get(searchParams$));
    const billing = searchParams.get("billing");
    const billingSessionId = searchParams.get("billing_session_id");
    const credits = searchParams.get("credits");
    const concurrency = searchParams.get("concurrency");
    const attribution = readBillingReturnAttribution(searchParams);
    set(capturePresentationCheckoutReturn$);
    if (!billing && !credits && !concurrency && !attribution) {
      return;
    }

    if ((billing === "pro" || billing === "team") && billingSessionId) {
      await set(completePaidCheckout$, billingSessionId, signal);
      signal.throwIfAborted();
      // Another bootstrap owner may have consumed the same Stripe return while
      // this one was waiting for confirmation.
      if (get(searchParams$).get("billing_session_id") !== billingSessionId) {
        return;
      }
      if (attribution) {
        set(
          markBillingPurchaseCompleted$,
          attribution.checkout_kind,
          attribution,
        );
      } else {
        set(markBillingPurchaseCompleted$);
        captureBillingFunnelEvent("billing_purchase_completed", {});
      }
    }
    set(captureBillingRedirect$, searchParams, attribution);
    clearBillingReturnAttribution(searchParams);
    searchParams.delete("billing");
    searchParams.delete("billing_session_id");
    searchParams.delete("credits");
    searchParams.delete("credit_checkout_session_id");
    searchParams.delete("concurrency");
    set(replaceSearchParams$, searchParams);

    const toasts: string[] = [];
    if (billing === "pro" || billing === "team") {
      const plan =
        billing === "pro"
          ? i18n.t(($) => {
              return $.billing.plans.pro.name;
            })
          : i18n.t(($) => {
              return $.billing.plans.team.name;
            });
      toasts.push(
        i18n.t(
          ($) => {
            return $.billing.toasts.checkoutCompleted;
          },
          { plan },
        ),
      );
    }
    if (credits === "purchased") {
      toasts.push(
        i18n.t(($) => {
          return $.billing.toasts.creditsAdded;
        }),
      );
    }
    if (concurrency === "purchased") {
      toasts.push(
        i18n.t(($) => {
          return $.billing.toasts.concurrencyAdded;
        }),
      );
    }
    if (concurrency === "reduced") {
      toasts.push(
        i18n.t(($) => {
          return $.billing.toasts.concurrencyReduced;
        }),
      );
    }
    if (toasts.length > 0) {
      for (const message of toasts) {
        toast.success(message);
      }
      set(reloadBillingStatus$);
    }
  },
);

const reloadBillingStatusFromRealtime$ = command(
  async ({ set }, signal: AbortSignal) => {
    set(reloadBillingStatus$);
    set(reloadUsagePackManagement$);
    set(reloadUsageRecords$);
    set(refreshOrgMembers$);
    await set(reconcilePendingBillingPayment$, signal);
    signal.throwIfAborted();
    return false;
  },
);

export const setupBillingRealtime$ = command(({ set }, signal: AbortSignal) => {
  set(
    setAblyLoop$,
    {
      scope: "member",
      topic: "billing:changed",
      loopCommand$: reloadBillingStatusFromRealtime$,
    },
    signal,
  );
});

function checkoutReturnUrl(): URL {
  return new URL(window.location.pathname, window.location.origin);
}

function buildStripeCheckoutUrls(
  baseUrl: URL,
  attribution: BillingCheckoutAttribution,
  param: string,
  successValue: string,
  sessionParam?: string,
): { readonly successUrl: string; readonly cancelUrl: string } {
  const success = attributeBillingReturnUrl(new URL(baseUrl), attribution);
  success.searchParams.set(param, successValue);
  if (sessionParam) {
    success.searchParams.set(sessionParam, "{CHECKOUT_SESSION_ID}");
  }
  const cancel = attributeBillingReturnUrl(new URL(baseUrl), attribution);
  cancel.searchParams.set(param, "canceled");
  const rawSuccess = success.toString();
  return {
    successUrl: sessionParam
      ? rawSuccess.replace(
          `${sessionParam}=%7BCHECKOUT_SESSION_ID%7D`,
          `${sessionParam}={CHECKOUT_SESSION_ID}`,
        )
      : rawSuccess,
    cancelUrl: cancel.toString(),
  };
}

export const startUsagePackCheckout$ = command(
  async (
    { get, set },
    args: {
      readonly tier: "pro" | "team";
      readonly memberUsagePacks: readonly MemberUsagePack[];
    },
    newTab: boolean,
    signal: AbortSignal,
  ) => {
    const attribution = set(
      billingCheckoutAttribution$,
      "usage_pack",
      args.tier,
    );
    const currentUrl = new URL(window.location.href);
    if (
      attribution.entry_point === "presentation_slide_count" ||
      attribution.entry_point === "presentation_prompt_limit"
    ) {
      // Return to the composer instead of reopening the plans.
      currentUrl.searchParams.delete("settings");
      currentUrl.searchParams.delete("billingView");
    }
    const { successUrl, cancelUrl } = buildStripeCheckoutUrls(
      currentUrl,
      attribution,
      "billing",
      args.tier,
      "billing_session_id",
    );
    const createClient = get(apiClient$);
    const client = createClient(billingUsagePackCheckoutContract);
    const request: UsagePackCheckoutRequest = {
      tier: args.tier,
      supportsInAppPreview: true,
      memberUsagePacks: [...args.memberUsagePacks],
      successUrl,
      cancelUrl,
    };
    const result = await accept(
      client.create({
        body: request,
        fetchOptions: { signal },
      }),
      [200],
    );
    signal.throwIfAborted();
    set(capturePaidOnboardingCheckoutCreated$, attribution);
    captureBillingFunnelEvent("billing_checkout_created", { ...attribution });
    if (!("url" in result.body) && result.body.status === "preview") {
      set(internalSubscriptionPurchasePreview$, {
        purchaseType: "usage_pack",
        attribution,
        preview: result.body,
        request,
        newTab,
      });
      return;
    }
    if (!("url" in result.body)) {
      throw new Error(
        "Usage pack checkout returned an unexpected confirmation",
      );
    }
    set(capturePaidOnboardingRedirectToStripe$, attribution);
    signal.throwIfAborted();
    set(markBillingCheckoutStarted$, "usage_pack", attribution);
    openExternalUrl(result.body.url, newTab);
  },
);

function matchesPromotion(
  preview: Pick<
    UsagePackPurchasePreviewResponse,
    "promotion" | "promotionCodesEnabled"
  >,
  code: string,
) {
  return (
    preview.promotionCodesEnabled &&
    (code
      ? preview.promotion?.code.toLowerCase() === code.toLowerCase()
      : !preview.promotion)
  );
}

function purchasePromotionState(
  purchase:
    | SubscriptionPurchasePreviewState
    | CreditPurchasePreviewState
    | ConcurrencyPurchaseConfirmDialogState
    | null,
) {
  return {
    enabled: Boolean(purchase?.preview.promotionCodesEnabled),
    editor: purchase?.editor,
  };
}

export const billingPromotionStates = Object.freeze({
  subscription: computed((get) => {
    return purchasePromotionState(get(internalSubscriptionPurchasePreview$));
  }),
  credits: computed((get) => {
    return purchasePromotionState(get(internalCreditPurchasePreview$));
  }),
  concurrency: computed((get) => {
    const dialog = get(internalConcurrencyConfirmDialog$);
    return purchasePromotionState(
      dialog?.action === "purchase" ? dialog : null,
    );
  }),
  planChange: computed((get) => {
    const quote = get(activePlanChangeQuote$);
    return {
      enabled: Boolean(
        quote &&
        get(usagePackSubscriptionChangePreview$)?.promotionCodesEnabled,
      ),
      editor: quote?.editor,
    };
  }),
});

const writePromotionEditor$ = command(
  (
    { get, set },
    target: BillingPromotionTarget,
    editor: PromotionEditorState,
  ) => {
    if (target === "credits") {
      const current = get(internalCreditPurchasePreview$);
      if (current?.preview.promotionCodesEnabled) {
        set(internalCreditPurchasePreview$, { ...current, editor });
      }
      return;
    }
    if (target === "subscription") {
      const current = get(internalSubscriptionPurchasePreview$);
      if (current?.preview.promotionCodesEnabled) {
        set(internalSubscriptionPurchasePreview$, { ...current, editor });
      }
      return;
    }
    if (target === "planChange") {
      const quote = get(activePlanChangeQuote$);
      if (
        quote &&
        get(usagePackSubscriptionChangePreview$)?.promotionCodesEnabled
      ) {
        set(internalPlanChangeQuote$, { ...quote, editor });
      }
      return;
    }
    const current = get(internalConcurrencyConfirmDialog$);
    if (
      current?.action === "purchase" &&
      current.preview.promotionCodesEnabled
    ) {
      set(internalConcurrencyConfirmDialog$, { ...current, editor });
    }
  },
);

type PromotionRefreshResult = "applied" | "stale" | "invalid" | "failed";

function promotionFailureStatus(
  status: number,
  code: string,
): "invalid" | "failed" {
  return status === 400 && code ? "invalid" : "failed";
}

const requestSubscriptionPromotionPreview$ = command(
  async (
    { get, set },
    code: string,
    pendingEditor: PromotionEditorState,
    signal: AbortSignal,
  ): Promise<PromotionRefreshResult> => {
    const current = get(internalSubscriptionPurchasePreview$);
    if (!current) {
      return "stale";
    }
    const response = await accept(
      get(apiClient$)(billingUsagePackCheckoutContract).create({
        body: { ...current.request, ...(code ? { promotionCode: code } : {}) },
        fetchOptions: { signal },
      }),
      [200, 400, 409],
      signal,
      { showErrorToast: false },
    );
    signal.throwIfAborted();
    if (get(internalSubscriptionPurchasePreview$)?.editor !== pendingEditor) {
      return "stale";
    }
    // A previous API version might have ignored the promotionCode field.
    if (
      response.status !== 200 ||
      "url" in response.body ||
      response.body.status !== "preview" ||
      !matchesPromotion(response.body, code)
    ) {
      return promotionFailureStatus(response.status, code);
    }
    set(internalSubscriptionPurchasePreview$, {
      ...current,
      editor: undefined,
      preview: response.body,
    });
    return "applied";
  },
);

const requestCreditPromotionPreview$ = command(
  async (
    { get, set },
    code: string,
    pendingEditor: PromotionEditorState,
    signal: AbortSignal,
  ): Promise<PromotionRefreshResult> => {
    const current = get(internalCreditPurchasePreview$);
    if (!current) {
      return "stale";
    }
    const response = await accept(
      get(apiClient$)(billingCreditCheckoutContract).create({
        body: { ...current.request, ...(code ? { promotionCode: code } : {}) },
        fetchOptions: { signal },
      }),
      [200, 400],
      signal,
      { showErrorToast: false },
    );
    signal.throwIfAborted();
    if (get(internalCreditPurchasePreview$)?.editor !== pendingEditor) {
      return "stale";
    }
    if (
      response.status !== 200 ||
      "url" in response.body ||
      !matchesPromotion(response.body, code)
    ) {
      return promotionFailureStatus(response.status, code);
    }
    set(internalCreditPurchasePreview$, {
      ...current,
      editor: undefined,
      preview: response.body,
    });
    return "applied";
  },
);

const requestPlanChangePromotionPreview$ = command(
  async (
    { get, set },
    code: string,
    pendingEditor: PromotionEditorState,
    signal: AbortSignal,
  ): Promise<PromotionRefreshResult> => {
    const quote = get(activePlanChangeQuote$);
    if (!quote) {
      return "stale";
    }
    const response = await accept(
      get(apiClient$)(
        billingUsagePackManagementContract,
      ).previewSubscriptionChange({
        body: { ...quote.request, ...(code ? { promotionCode: code } : {}) },
        fetchOptions: { signal },
      }),
      [200, 400, 409],
      signal,
      { showErrorToast: false },
    );
    signal.throwIfAborted();
    if (get(activePlanChangeQuote$)?.editor !== pendingEditor) {
      return "stale";
    }
    if (
      response.status !== 200 ||
      response.body.checkoutUrl ||
      !matchesPromotion(response.body, code)
    ) {
      return promotionFailureStatus(response.status, code);
    }
    set(internalPlanChangeQuote$, {
      request: quote.request,
      changeId: response.body.changeId,
    });
    set(setUsagePackSubscriptionChangePreview$, response.body);
    return "applied";
  },
);

const requestConcurrencyPromotionPreview$ = command(
  async (
    { get, set },
    code: string,
    pendingEditor: PromotionEditorState,
    signal: AbortSignal,
  ): Promise<PromotionRefreshResult> => {
    const current = get(internalConcurrencyConfirmDialog$);
    if (current?.action !== "purchase") {
      return "stale";
    }
    const response = await accept(
      get(apiClient$)(billingConcurrencyCheckoutContract).preview({
        body: {
          quantity: current.quantity,
          returnUrl: current.returnUrl,
          supportsInAppPreview: true,
          ...(code ? { promotionCode: code } : {}),
        },
        fetchOptions: { signal },
      }),
      [200, 400, 409],
      signal,
      { showErrorToast: false },
    );
    signal.throwIfAborted();
    const latest = get(internalConcurrencyConfirmDialog$);
    if (latest?.action !== "purchase" || latest.editor !== pendingEditor) {
      return "stale";
    }
    if (
      response.status !== 200 ||
      !response.body.paymentMethodPreviewToken ||
      !matchesPromotion(response.body, code)
    ) {
      return promotionFailureStatus(response.status, code);
    }
    set(internalConcurrencyConfirmDialog$, {
      ...current,
      editor: undefined,
      preview: response.body,
    });
    return "applied";
  },
);

export const editBillingPromotion$ = command(
  ({ set }, target: BillingPromotionTarget, code: string) => {
    set(writePromotionEditor$, target, { code, status: "editing" });
  },
);

const promotionRequests = Object.freeze({
  subscription: requestSubscriptionPromotionPreview$,
  planChange: requestPlanChangePromotionPreview$,
  concurrency: requestConcurrencyPromotionPreview$,
  credits: requestCreditPromotionPreview$,
});

export const refreshBillingPromotion$ = command(
  async (
    { get, set },
    target: BillingPromotionTarget,
    remove: boolean,
    signal: AbortSignal,
  ) => {
    const { enabled, editor } = get(billingPromotionStates[target]);
    if (!enabled) {
      return;
    }
    const code = remove ? "" : (editor?.code.trim() ?? "");
    if (!remove && !code) {
      return;
    }
    const pendingEditor: PromotionEditorState = { code, status: "editing" };
    set(writePromotionEditor$, target, pendingEditor);
    const result = await set(
      promotionRequests[target],
      code,
      pendingEditor,
      signal,
    );
    signal.throwIfAborted();
    if (result === "invalid" || result === "failed") {
      set(writePromotionEditor$, target, { code, status: result });
    }
  },
);

export const confirmSubscriptionPurchase$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const state = get(internalSubscriptionPurchasePreview$);
    if (!state) {
      throw new Error("Subscription purchase preview is not available");
    }
    if (state.editor) {
      return;
    }
    set(markBillingCheckoutStarted$, state.purchaseType, state.attribution);
    const createClient = get(apiClient$);
    const response = await accept(
      createClient(billingUsagePackCheckoutContract).create({
        body: { ...state.request, previewToken: state.preview.previewToken },
        fetchOptions: { signal },
      }),
      [200, 409],
      signal,
    );
    signal.throwIfAborted();
    if (response.status === 409) {
      if (!state.preview.promotionCodesEnabled) {
        throw new Error("Subscription preview expired");
      }
      set(internalSubscriptionPurchasePreview$, {
        ...state,
        editor: {
          code: state.preview.promotion?.code ?? "",
          status: "expired",
        },
      });
      return;
    }
    if ("url" in response.body) {
      set(capturePaidOnboardingRedirectToStripe$, state.attribution);
      signal.throwIfAborted();
      openExternalUrl(response.body.url, state.newTab);
      return;
    }
    if (response.body.status === "preview") {
      if (
        state.purchaseType === "usage_pack" &&
        response.body.purchaseType === "usage_pack"
      ) {
        set(internalSubscriptionPurchasePreview$, {
          ...state,
          preview: response.body,
        });
        return;
      }
      throw new Error("Subscription preview refresh changed purchase type");
    }
    if (
      response.body.status === "pending_payment" ||
      response.body.status === "checkout_required"
    ) {
      openExternalUrl(paymentActionRedirectUrl(response.body), state.newTab);
      return;
    }
    set(markBillingPurchaseCompleted$, state.purchaseType, state.attribution);
    set(internalSubscriptionPurchasePreview$, null);
    set(reloadBillingStatus$);
    toast.success(
      i18n.t(($) => {
        return $.billing.toasts.subscriptionChangeConfirmed;
      }),
    );
  },
);

export type UsagePackMigrationConfirmArgs =
  | {
      readonly kind: "initial";
      readonly migrationId: string;
    }
  | {
      readonly kind: "revision";
      readonly migrationId: string;
      readonly targetTier: "pro" | "team";
      readonly memberUsagePacks: readonly MemberUsagePack[];
    };

export const previewUsagePackMigration$ = command(
  async (
    { get, set },
    args: {
      readonly migrationId?: string;
      readonly targetTier: "pro" | "team";
      readonly memberUsagePacks: readonly MemberUsagePack[];
    },
    signal: AbortSignal,
  ) => {
    const client = get(apiClient$)(billingUsagePackMigrationContract);
    const body = {
      targetTier: args.targetTier,
      memberUsagePacks: [...args.memberUsagePacks],
    };
    if (args.migrationId) {
      const result = await accept(
        client.previewRevision({
          params: { migrationId: args.migrationId },
          body,
          fetchOptions: { signal },
        }),
        [200],
      );
      signal.throwIfAborted();
      set(setUsagePackMigrationPreview$, {
        kind: "revision",
        preview: result.body,
      });
      return result.body;
    }
    const result = await accept(
      client.preview({ body, fetchOptions: { signal } }),
      [200],
    );
    signal.throwIfAborted();
    set(setUsagePackMigrationPreview$, {
      kind: "initial",
      preview: result.body,
    });
    return result.body;
  },
);

export const confirmUsagePackMigration$ = command(
  async (
    { get, set },
    args: UsagePackMigrationConfirmArgs,
    signal: AbortSignal,
  ) => {
    let previewToken: string | undefined;
    if (args.kind === "revision") {
      const previewState = get(usagePackMigrationPreview$);
      if (
        previewState?.kind !== "revision" ||
        previewState.preview.migrationId !== args.migrationId ||
        previewState.preview.targetTier !== args.targetTier
      ) {
        throw new Error("Usage pack migration revision preview is not open");
      }
      previewToken = previewState.preview.previewToken;
    }
    const attribution = set(
      billingCheckoutAttribution$,
      "usage_pack_migration",
    );
    set(markBillingCheckoutStarted$, "usage_pack_migration", attribution);
    const client = get(apiClient$)(billingUsagePackMigrationContract);
    await (args.kind === "revision" && previewToken !== undefined
      ? accept(
          client.confirmRevision({
            params: { migrationId: args.migrationId },
            body: {
              targetTier: args.targetTier,
              memberUsagePacks: [...args.memberUsagePacks],
              previewToken,
            },
            fetchOptions: { signal },
          }),
          [200],
        )
      : accept(
          client.confirm({
            params: { migrationId: args.migrationId },
            body: {},
            fetchOptions: { signal },
          }),
          [200],
        ));
    signal.throwIfAborted();
    captureBillingFunnelEvent("billing_change_confirmed", { ...attribution });
    toast.success(
      i18n.t(($) => {
        return $.billing.toasts.subscriptionChangeConfirmed;
      }),
    );
    set(setUsagePackMigrationPreview$, null);
    set(reloadUsagePackMigration$);
    if (args.kind === "initial") {
      set(reloadUsagePackManagement$);
    }
    set(reloadBillingStatus$);
  },
);

interface PlanChangeQuote {
  readonly changeId: string;
  readonly request: {
    readonly targetTier: "pro" | "team";
    readonly memberUsagePacks: MemberUsagePack[];
    readonly supportsInAppPreview: true;
    readonly returnUrl: string;
  };
  readonly editor?: PromotionEditorState;
}
const internalPlanChangeQuote$ = state<PlanChangeQuote | null>(null);
const activePlanChangeQuote$ = computed((get) => {
  const quote = get(internalPlanChangeQuote$);
  return quote &&
    get(usagePackSubscriptionChangePreview$)?.changeId === quote.changeId
    ? quote
    : null;
});
export const planChangePromotionEditor$ = computed((get) => {
  return get(activePlanChangeQuote$)?.editor;
});

export const previewUsagePackSubscriptionChange$ = command(
  async (
    { get, set },
    args: {
      readonly targetTier: "pro" | "team";
      readonly memberUsagePacks: readonly MemberUsagePack[];
    },
    signal: AbortSignal,
  ) => {
    const attribution = set(
      billingCheckoutAttribution$,
      "usage_pack_change",
      args.targetTier,
    );
    const createClient = get(apiClient$);
    const client = createClient(billingUsagePackManagementContract);
    const request = {
      targetTier: args.targetTier,
      memberUsagePacks: [...args.memberUsagePacks],
      supportsInAppPreview: true as const,
      returnUrl: attributeBillingReturnUrl(
        checkoutReturnUrl(),
        attribution,
      ).toString(),
    };
    const preview = await accept(
      client.previewSubscriptionChange({
        body: request,
        fetchOptions: { signal },
      }),
      [200],
    );
    signal.throwIfAborted();
    captureBillingFunnelEvent("billing_checkout_created", { ...attribution });
    if (preview.body.checkoutUrl) {
      set(markBillingCheckoutStarted$, "usage_pack_change", attribution);
      window.location.href = preview.body.checkoutUrl;
      return null;
    }
    set(internalPlanChangeQuote$, { request, changeId: preview.body.changeId });
    set(setUsagePackSubscriptionChangePreview$, preview.body);
    return preview.body;
  },
);

export const closeUsagePackSubscriptionChangePreview$ = command(({ set }) => {
  set(setUsagePackSubscriptionChangePreview$, null);
});

export const confirmUsagePackSubscriptionChange$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const preview = get(usagePackSubscriptionChangePreview$);
    if (!preview || get(planChangePromotionEditor$)) {
      throw new Error("Usage pack subscription change preview is not open");
    }
    const attribution = set(
      billingCheckoutAttribution$,
      "usage_pack_change",
      preview.targetTier,
    );
    set(markBillingCheckoutStarted$, "usage_pack_change", attribution);
    const createClient = get(apiClient$);
    const client = createClient(billingUsagePackManagementContract);
    const result = await accept(
      client.confirmSubscriptionChange({
        body: {
          changeId: preview.changeId,
          ...(preview.paymentMethodPreviewToken
            ? {
                paymentMethodPreviewToken: preview.paymentMethodPreviewToken,
              }
            : {}),
        },
        fetchOptions: { signal },
      }),
      [200, 409],
    );
    signal.throwIfAborted();
    if (result.status !== 200) {
      const quote = get(activePlanChangeQuote$);
      if (
        quote &&
        preview.promotionCodesEnabled &&
        quote.changeId === preview.changeId
      ) {
        set(internalPlanChangeQuote$, {
          ...quote,
          editor: { code: preview.promotion?.code ?? "", status: "expired" },
        });
        return null;
      }
      throw new Error("Subscription quote changed");
    }
    if (
      result.body.status === "pending_payment" ||
      result.body.status === "checkout_required"
    ) {
      openExternalUrl(paymentActionRedirectUrl(result.body));
      return result.body;
    }
    captureBillingFunnelEvent("billing_change_confirmed", { ...attribution });
    toast.success(
      i18n.t(($) => {
        return $.billing.toasts.subscriptionChangeConfirmed;
      }),
    );
    set(setUsagePackSubscriptionChangePreview$, null);
    set(reloadUsagePackManagement$);
    set(reloadBillingStatus$);
    return result.body;
  },
);

export const startCreditCheckout$ = command(
  async (
    { get, set },
    selection: CreditCheckoutSelection,
    newTab: boolean,
    origin: CreditPurchaseOrigin,
    signal: AbortSignal,
  ) => {
    const entry = get(billingEntryAttribution$);
    if (origin !== "billing" || entry?.entry_point !== "credit_balance") {
      const creditEntryPoint =
        origin === "chat"
          ? "chat_credits"
          : origin === "sidebar"
            ? "sidebar_credits"
            : origin === "pwa_me"
              ? "pwa_me_credits"
              : "billing_credits";
      set(recordBillingEntry$, creditEntryPoint);
    }
    const attribution = set(billingCheckoutAttribution$, "credits");
    const { successUrl, cancelUrl } = buildStripeCheckoutUrls(
      checkoutReturnUrl(),
      attribution,
      "credits",
      "purchased",
      "credit_checkout_session_id",
    );

    const createClient = get(apiClient$);
    const client = createClient(billingCreditCheckoutContract);
    const request: CreditCheckoutRequest = {
      credits: selection.credits,
      ...(selection.customAmount === true ? { customAmount: true } : {}),
      supportsInAppPreview: true,
      successUrl,
      cancelUrl,
    };
    const result = await accept(
      client.create({
        body: request,
        fetchOptions: { signal },
      }),
      [200],
    );
    signal.throwIfAborted();
    captureBillingFunnelEvent("billing_checkout_created", { ...attribution });
    if (!("url" in result.body)) {
      set(internalCreditPurchasePreview$, {
        origin,
        attribution,
        request,
        preview: result.body,
      });
      return;
    }
    // Hosted Checkout remains the fallback when saved billing is unavailable.
    signal.throwIfAborted();
    set(markBillingCheckoutStarted$, "credits", attribution);
    openExternalUrl(result.body.url, newTab);
  },
);

export const confirmCreditPurchase$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const previewState = get(internalCreditPurchasePreview$);
    if (!previewState) {
      throw new Error("Credit purchase preview is not available");
    }
    if (previewState.editor) {
      return;
    }
    const { preview, attribution } = previewState;
    set(markBillingCheckoutStarted$, "credits", attribution);
    const createClient = get(apiClient$);
    const client = createClient(billingCreditCheckoutContract);
    const result = await accept(
      client.confirm({
        body: { previewToken: preview.previewToken },
        fetchOptions: { signal },
      }),
      [200, 400],
      signal,
    );
    signal.throwIfAborted();
    if (result.status === 400) {
      if (!preview.promotion) {
        throw new Error("Credit purchase preview expired");
      }
      set(internalCreditPurchasePreview$, {
        ...previewState,
        editor: { code: preview.promotion.code, status: "expired" },
      });
      return;
    }
    if (
      result.body.status === "pending_payment" ||
      result.body.status === "checkout_required"
    ) {
      openExternalUrl(paymentActionRedirectUrl(result.body));
      return;
    }
    set(markBillingPurchaseCompleted$, "credits", attribution);
    set(internalCreditPurchasePreview$, null);
    set(reloadBillingStatus$);
    toast.success(
      i18n.t(($) => {
        return $.billing.toasts.creditPurchaseConfirmed;
      }),
    );
  },
);

export const startConcurrencyCheckout$ = command(
  async (
    { get, set },
    quantity: number,
    newTab: boolean,
    origin: ConcurrencyPurchaseOrigin,
    signal: AbortSignal,
  ) => {
    const dialog = get(internalConcurrencyConfirmDialog$);
    const purchase = dialog?.action === "purchase" ? dialog : null;
    if (purchase && (purchase.editor || purchase.quantity !== quantity)) {
      return;
    }
    if (!purchase) {
      set(
        recordBillingEntry$,
        origin === "queue" ? "queue_concurrency" : "billing_concurrency",
      );
    }
    const attribution = purchase
      ? purchase.attribution
      : set(billingCheckoutAttribution$, "concurrency");
    if (purchase) {
      set(markBillingCheckoutStarted$, "concurrency", attribution);
    }
    const successUrl = attributeBillingReturnUrl(
      new URL("/", window.location.origin),
      attribution,
    );
    successUrl.searchParams.set("concurrency", "purchased");
    const cancelUrl = attributeBillingReturnUrl(
      checkoutReturnUrl(),
      attribution,
    );
    cancelUrl.searchParams.set("concurrency", "canceled");

    const paymentMethodPreviewToken =
      purchase?.preview.paymentMethodPreviewToken;
    const result = await accept(
      get(apiClient$)(billingConcurrencyCheckoutContract).create({
        body: {
          quantity,
          ...(paymentMethodPreviewToken ? { paymentMethodPreviewToken } : {}),
          successUrl: successUrl.toString(),
          cancelUrl: cancelUrl.toString(),
        },
        fetchOptions: { signal },
      }),
      [200, 409],
    );
    signal.throwIfAborted();
    if (result.status === 409) {
      if (
        purchase?.preview.promotionCodesEnabled &&
        get(internalConcurrencyConfirmDialog$) === purchase
      ) {
        set(internalConcurrencyConfirmDialog$, {
          ...purchase,
          editor: {
            code: purchase.preview.promotion?.code ?? "",
            status: "expired",
          },
        });
      } else {
        toast.error(result.body.error.message);
      }
      return;
    }
    if (!purchase) {
      captureBillingFunnelEvent("billing_checkout_created", { ...attribution });
      set(markBillingCheckoutStarted$, "concurrency", attribution);
    }
    if (result.body.url === successUrl.toString()) {
      set(markBillingPurchaseCompleted$, "concurrency", attribution);
      set(bumpBillingReload$);
      set(internalConcurrencyConfirmDialog$, null);
      set(purchaseDialog$, null);
      toast.success(
        i18n.t(($) => {
          return $.billing.toasts.concurrencyAdded;
        }),
      );
      return;
    }
    openExternalUrl(result.body.url, newTab);
  },
);

export const openConcurrencyPurchaseReview$ = command(
  async (
    { get, set },
    quantity: number,
    newTab: boolean,
    origin: ConcurrencyPurchaseOrigin,
    signal: AbortSignal,
  ): Promise<void> => {
    const dialog = get(purchaseDialog$);
    if (origin === "billing" && !dialog) {
      return;
    }
    set(
      recordBillingEntry$,
      origin === "queue" ? "queue_concurrency" : "billing_concurrency",
    );
    const attribution = set(billingCheckoutAttribution$, "concurrency");
    const createClient = get(apiClient$);
    const client = createClient(billingConcurrencyCheckoutContract);
    const returnUrl = attributeBillingReturnUrl(
      checkoutReturnUrl(),
      attribution,
    ).toString();
    const result = await accept(
      client.preview({
        body: {
          quantity,
          supportsInAppPreview: true,
          returnUrl,
        },
        fetchOptions: { signal },
      }),
      [200],
    );
    signal.throwIfAborted();
    if (origin === "billing") {
      if (
        dialog !== get(purchaseDialog$) ||
        get(internalConcurrencySubscriptionQuantity$) !== quantity
      ) {
        return;
      }
      set(purchaseDialog$, null);
    }
    captureBillingFunnelEvent("billing_checkout_created", { ...attribution });
    if (result.body.checkoutUrl) {
      set(markBillingCheckoutStarted$, "concurrency", attribution);
      openExternalUrl(result.body.checkoutUrl, newTab);
      return;
    }
    set(internalConcurrencyConfirmDialog$, {
      action: "purchase",
      returnUrl,
      attribution,
      newTab,
      origin,
      quantity,
      preview: result.body,
    });
  },
);

interface ConcurrencySubscriptionChangePreviewArgs {
  readonly subscriptionId: string;
  readonly quantity: number;
}

const loadConcurrencySubscriptionChangePreview$ = command(
  async (
    { get, set },
    args: ConcurrencySubscriptionChangePreviewArgs,
    signal: AbortSignal,
  ): Promise<ConcurrencySubscriptionChangePreviewResponse | null> => {
    const attribution = set(billingCheckoutAttribution$, "concurrency_change");
    const createClient = get(apiClient$);
    const client = createClient(billingConcurrencySubscriptionContract);
    const result = await accept(
      client.previewChange({
        params: { subscriptionId: args.subscriptionId },
        body: {
          quantity: args.quantity,
          supportsInAppPreview: true,
          returnUrl: attributeBillingReturnUrl(
            checkoutReturnUrl(),
            attribution,
          ).toString(),
        },
        fetchOptions: { signal },
      }),
      [200],
    );
    signal.throwIfAborted();
    captureBillingFunnelEvent("billing_checkout_created", { ...attribution });
    if (result.body.checkoutUrl) {
      set(markBillingCheckoutStarted$, "concurrency_change", attribution);
      window.location.href = result.body.checkoutUrl;
      return null;
    }
    return result.body;
  },
);

export const previewConcurrencySubscriptionChange$ = command(
  async (
    { set },
    args: ConcurrencySubscriptionChangePreviewArgs,
    signal: AbortSignal,
  ) => {
    const preview = await set(
      loadConcurrencySubscriptionChangePreview$,
      args,
      signal,
    );
    signal.throwIfAborted();
    if (!preview) {
      return;
    }
    set(internalConcurrencyConfirmDialog$, (dialog) => {
      if (
        !dialog ||
        dialog.action !== "change" ||
        dialog.subscriptionId !== args.subscriptionId ||
        dialog.targetQuantity !== args.quantity
      ) {
        return dialog;
      }
      return { ...dialog, preview };
    });
  },
);

export const openConcurrencyChangeReview$ = command(
  async (
    { set },
    args: {
      readonly subscriptionId: string;
      readonly currentQuantity: number;
      readonly targetQuantity: number;
      readonly canReduce: boolean;
    },
    signal: AbortSignal,
  ) => {
    set(recordBillingEntry$, "queue_concurrency");
    const preview = await set(
      loadConcurrencySubscriptionChangePreview$,
      {
        subscriptionId: args.subscriptionId,
        quantity: args.targetQuantity,
      },
      signal,
    );
    signal.throwIfAborted();
    if (!preview) {
      return;
    }
    set(internalConcurrencyConfirmDialog$, {
      action: "change",
      subscriptionId: args.subscriptionId,
      currentQuantity: args.currentQuantity,
      canReduce: args.canReduce,
      changeMode: "quantity",
      targetQuantity: args.targetQuantity,
      preview,
    });
  },
);

export const confirmConcurrencySubscriptionChange$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const dialog = get(internalConcurrencyConfirmDialog$);
    if (dialog?.action !== "change" || !dialog.preview) {
      throw new Error("Concurrency change preview is not available");
    }
    const attribution = set(billingCheckoutAttribution$, "concurrency_change");
    set(markBillingCheckoutStarted$, "concurrency_change", attribution);
    const createClient = get(apiClient$);
    const client = createClient(billingConcurrencySubscriptionContract);
    const result = await accept(
      client.confirmChange({
        params: { subscriptionId: dialog.subscriptionId },
        body: {
          quantity: dialog.preview.targetQuantity,
          ...(dialog.preview.paymentMethodPreviewToken
            ? {
                paymentMethodPreviewToken:
                  dialog.preview.paymentMethodPreviewToken,
              }
            : {}),
        },
        fetchOptions: { signal },
      }),
      [200],
    );
    signal.throwIfAborted();
    if (
      result.body.status === "pending_payment" ||
      result.body.status === "checkout_required"
    ) {
      openExternalUrl(paymentActionRedirectUrl(result.body));
      return;
    }
    captureBillingFunnelEvent("billing_change_confirmed", { ...attribution });
    set(bumpBillingReload$);
    set(internalConcurrencyConfirmDialog$, null);
    const effectiveAt = result.body.effectiveAt;
    toast.success(
      i18n.t(($) => {
        return effectiveAt
          ? $.billing.toasts.concurrencyReduced
          : $.billing.toasts.concurrencyChanged;
      }),
    );
  },
);

export const cancelConcurrencySubscription$ = command(
  async ({ get, set }, subscriptionId: string, signal: AbortSignal) => {
    const createClient = get(apiClient$);
    const client = createClient(billingConcurrencySubscriptionContract);
    const result = await accept(
      client.cancel({
        params: { subscriptionId },
        body: {},
        fetchOptions: { signal },
      }),
      [200],
    );
    signal.throwIfAborted();
    set(bumpBillingReload$);
    set(internalConcurrencyConfirmDialog$, null);
    const effectiveDate = formatEffectiveDate(
      result.body.currentPeriodEnd,
      get(monthDayYearFormat$),
    );
    toast.success(
      effectiveDate
        ? i18n.t(
            ($) => {
              return $.billing.toasts.concurrencyCanceledDate;
            },
            { date: effectiveDate },
          )
        : i18n.t(($) => {
            return $.billing.toasts.concurrencyCanceled;
          }),
    );
  },
);

export const restoreConcurrencySubscription$ = command(
  async ({ get, set }, subscriptionId: string, signal: AbortSignal) => {
    const createClient = get(apiClient$);
    const client = createClient(billingConcurrencySubscriptionContract);
    await accept(
      client.restore({
        params: { subscriptionId },
        body: {},
        fetchOptions: { signal },
      }),
      [200],
    );
    signal.throwIfAborted();
    set(bumpBillingReload$);
    set(internalConcurrencyConfirmDialog$, null);
    toast.success(
      i18n.t(($) => {
        return $.billing.toasts.concurrencyRestored;
      }),
    );
  },
);

export const openBillingPortal$ = command(
  async ({ get, set }, newTab: boolean, signal: AbortSignal) => {
    set(recordBillingEntry$, "billing_portal");
    const attribution = set(billingCheckoutAttribution$, "portal");
    const createClient = get(apiClient$);
    const client = createClient(billingPortalContract);
    const result = await accept(
      client.create({
        body: {
          returnUrl: attributeBillingReturnUrl(
            new URL(window.location.href),
            attribution,
          ).toString(),
        },
        fetchOptions: { signal },
      }),
      [200],
    );
    signal.throwIfAborted();
    openExternalUrl(result.body.url, newTab);
  },
);

// ---------------------------------------------------------------------------
// Downgrade dialog commands
// ---------------------------------------------------------------------------

export const openDowngradeDialog$ = command(({ set }) => {
  set(internalDowngradeDialogOpen$, true);
});

export const closeDowngradeDialog$ = command(({ set }) => {
  set(internalDowngradeDialogOpen$, false);
});

export const openRestoreDialog$ = command(({ set }) => {
  set(internalRestoreDialogOpen$, true);
});

export const closeRestoreDialog$ = command(({ set }) => {
  set(internalRestoreDialogOpen$, false);
});

export const confirmDowngrade$ = command(
  async (
    { get, set },
    targetTier: DowngradeTargetTier,
    signal: AbortSignal,
  ) => {
    const createClient = get(apiClient$);
    const client = createClient(billingDowngradeContract);
    const result = await accept(
      client.create({
        body: {
          targetTier,
          returnUrl: returnUrlWithPendingPayment(
            `${DOWNGRADE_PENDING_PREFIX}${targetTier}`,
          ),
        },
        fetchOptions: { signal },
      }),
      [200],
    );
    signal.throwIfAborted();
    const response = result.body;
    if (!("success" in response)) {
      set(pendingBillingPayment$, targetTier);
      set(internalDowngradeDialogOpen$, false);
      window.location.assign(response.checkoutUrl);
      return;
    }

    set(pendingBillingPayment$, null);
    set(internalDowngradeDialogOpen$, false);
    // Reload billing status and org tier to reflect the change
    set(refreshOrg$);
    set(bumpBillingReload$);
    toast.success(
      downgradeSuccessToastMessage(
        targetTier,
        response.effectiveDate,
        get(monthDayYearFormat$),
      ),
    );
  },
);

export const restorePlan$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    set(recordBillingEntry$, "billing_settings");
    const attribution = set(billingCheckoutAttribution$, "plan_restore");
    const createClient = get(apiClient$);
    const client = createClient(billingRestoreContract);
    const result = await accept(
      client.create({
        body: {
          returnUrl: attributeBillingReturnUrl(
            new URL(returnUrlWithPendingPayment(RESTORE_PENDING_VALUE)),
            attribution,
          ).toString(),
        },
        fetchOptions: { signal },
      }),
      [200],
    );
    signal.throwIfAborted();
    if (result.body.status === "payment_method_required") {
      set(pendingBillingPayment$, "restore");
      set(internalRestoreDialogOpen$, false);
      window.location.assign(result.body.checkoutUrl);
      return;
    }

    captureBillingFunnelEvent("billing_change_confirmed", { ...attribution });
    set(pendingBillingPayment$, null);
    set(internalRestoreDialogOpen$, false);
    set(refreshOrg$);
    set(bumpBillingReload$);
    toast.success(
      i18n.t(($) => {
        return $.billing.toasts.planRestored;
      }),
    );
  },
);

// ---------------------------------------------------------------------------
// Auto-recharge config (reload pattern)
// ---------------------------------------------------------------------------

/**
 * Pure computed derived from billingStatusAsync$.
 * Re-derives automatically when billingReload$ bumps (after save).
 * The component reads this via useLastLoadable for display and form values.
 */
export const autoRechargeConfig$ = computed(async (get) => {
  const status = await get(billingStatusAsync$);
  const ar = status.autoRecharge;
  return {
    enabled: ar.enabled,
    threshold: ar.threshold !== null ? String(ar.threshold) : "",
    amount: ar.amount !== null ? String(ar.amount) : "",
    disabledReason: ar.disabledReason,
  };
});

export const autoRechargeDraft$ = computed((get) => {
  return get(get(autoRechargeEditor$).draft$);
});

export const updateAutoRechargeDraft$ = command(
  ({ get, set }, patch: Partial<AutoRechargeDraft>) => {
    set(get(autoRechargeEditor$).update$, patch);
  },
);

/**
 * Auto-recharge has unsaved changes when any field in the draft overrides
 * differs from the saved config.
 */
export const autoRechargeDirty$ = computed(async (get) => {
  const config = await get(autoRechargeConfig$);
  const draft = get(autoRechargeDraft$);
  return (
    (draft.enabled !== undefined && draft.enabled !== config.enabled) ||
    (draft.threshold !== undefined && draft.threshold !== config.threshold) ||
    (draft.amount !== undefined && draft.amount !== config.amount)
  );
});

export const discardAutoRecharge$ = command(({ get, set }) => {
  set(get(autoRechargeEditor$).discard$);
});

// ---------------------------------------------------------------------------
// Auto-recharge save
// ---------------------------------------------------------------------------

export const saveAutoRecharge$ = command(
  async (
    { get, set },
    config: { enabled: boolean; threshold?: number; amount?: number },
    signal: AbortSignal,
  ) => {
    const editor = get(autoRechargeEditor$);
    const submitted = get(editor.draft$);
    const entry = set(recordBillingEntry$, "billing_auto_recharge");
    const createClient = get(apiClient$);
    const client = createClient(billingAutoRechargeContract);
    await accept(
      client.update({
        body: config,
        fetchOptions: { signal },
      }),
      [200],
      signal,
    );
    signal.throwIfAborted();
    if (get(autoRechargeEditor$) !== editor) {
      return;
    }
    captureBillingFunnelEvent("billing_change_confirmed", {
      ...entry,
      checkout_kind: "auto_recharge",
      enabled: config.enabled,
    });
    // Kick off a refetch first so autoRechargeConfig$ has a new in-flight
    // promise carrying the just-saved values.
    set(bumpBillingReload$);
    // Keep the optimistic overrides in place until the refetch resolves.
    // Otherwise there's a visible flash between the override-clear and the
    // refetch-complete where `displayEnabled` falls back to the stale
    // last-resolved config (useLastLoadable returns the pre-save value):
    // toggling ON and saving would blink to OFF for ~one network RTT, and
    // the unsaved-bar briefly disappears because `autoRechargeDirty$` goes
    // false when all overrides are null against the stale config. If the
    // refetch fails, `accept()` inside billingStatusAsync$ already surfaces
    // the error; the unsaved form values remain available to edit or discard.
    await get(autoRechargeConfig$);
    signal.throwIfAborted();
    if (get(autoRechargeEditor$) !== editor) {
      return;
    }
    // Keep edits made while either the PUT or its read-back was pending.
    if (get(editor.draft$) === submitted) {
      set(editor.discard$);
    }
    toast.success(
      i18n.t(($) => {
        return $.billing.toasts.autoRechargeUpdated;
      }),
    );
  },
);

// ---------------------------------------------------------------------------
// Invoices
// ---------------------------------------------------------------------------

export const invoicesAsync$ = computed(async (get) => {
  const createClient = get(apiClient$);
  const client = createClient(billingInvoicesContract);
  const result = await accept(client.get(), [200]);
  return result.body;
});

// ---------------------------------------------------------------------------
// Buy credits form state (Billing page > Buy credits section)
// ---------------------------------------------------------------------------

export type BuyCreditsSelection = 10 | 20 | 50 | "custom";

const internalBuyCreditsSelection$ = state<BuyCreditsSelection>(20);
const internalBuyCreditsCustomDollars$ = state("");

export const buyCreditsSelection$ = computed((get) => {
  return get(internalBuyCreditsSelection$);
});
export const buyCreditsCustomDollars$ = computed((get) => {
  return get(internalBuyCreditsCustomDollars$);
});

export const setBuyCreditsSelection$ = command(
  ({ set }, value: BuyCreditsSelection) => {
    set(internalBuyCreditsSelection$, value);
  },
);
export const setBuyCreditsCustomDollars$ = command(({ set }, value: string) => {
  set(internalBuyCreditsCustomDollars$, value);
});
