import { waitUntil } from "../context/wait-until";
import { deliverMarketingRewardEvents$ } from "../services/marketing-reward-event-delivery.service";
import {
  invalidateGetStartedInvitationClaim$,
  linkGetStartedInvitation$,
  prepareGetStartedInvitation$,
  revokeGetStartedInvitation$,
} from "../services/get-started-invitation.service";
import { command, computed, type Command } from "ccstate";
import { users } from "@okouai/db/schema/user";
import { orgMetadata } from "@okouai/db/schema/org-metadata";
import { orgPlanEntitlements } from "@okouai/db/runtime/org-plan-entitlement";
import { usagePackSubscriptions } from "@okouai/db/schema/usage-pack-subscription";
import { and, desc, eq, isNotNull, lt, notInArray, sql } from "drizzle-orm";
import type { UsagePackUsd } from "@okouai/api-contracts/contracts/billing";
import { orgInviteContract } from "@okouai/api-contracts/contracts/org-member-routes";
import type { OrgRole } from "@okouai/api-contracts/contracts/org-members";

import { env, optionalEnv } from "../../lib/env";
import { billingRedirectAllowed } from "../../lib/billing-redirect";
import { logger } from "../../lib/log";
import { nowDate } from "../../lib/time";
import {
  badRequestMessage,
  conflict,
  providerUnavailable,
} from "../../lib/error";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { setResHeader$ } from "../context/hono";
import { bodyResultOf, pathParamsOf } from "../context/request";
import {
  clerk$,
  clerkOrganizationInvitationConflict,
  clerkRateLimit,
  isClerkInvitationEmailFormatError,
  isClerkInvitationNotPending,
  readClerkInvitationAuthority,
} from "../external/clerk";
import { db$, writeDb$ } from "../external/db";
import { getStripeClient } from "../external/stripe-client";
import { BillingClerkReadRateLimitError } from "../services/billing-clerk-directory.service";
import { parseBillingPaymentMethodPreviewToken } from "../services/billing-purchase-preview-token.service";
import { ORG_PLAN_ENTITLEMENT_TIER_VALUES } from "../services/org-plan-entitlement-tier-values";
import { runtimeStatusForEntitlement } from "../services/org-plan-entitlement-read.service";
import {
  confirmUsagePackInvitationPurchase$,
  createUsagePackInvitationPreview$,
  revokeUsagePackInvitationPurchase$,
  type UsagePackInvitationPurchaseConflictReason,
} from "../services/usage-pack-invitation-purchase.service";
import { TERMINAL_USAGE_PACK_SUBSCRIPTION_STATUSES } from "../services/usage-pack-subscription.service";
import {
  revalidateBillingPurchase,
  routeBillingPurchasePreview,
  type BillingPurchasePaymentMethod,
} from "../services/billing-payment-method.service";
import type { RouteEntry } from "../route-entry";
import { settle } from "../utils";
import { withBillingClerkRateLimit } from "./billing-clerk-rate-limit";

const log = logger("api:org-invite");

const adminRequired = Object.freeze({
  status: 403 as const,
  body: Object.freeze({
    error: Object.freeze({
      message: "Access denied",
      code: "FORBIDDEN",
    }),
  }),
});

const FREE_PLAN_KEY = "limited-free-1";

const activePlanRequired = Object.freeze({
  status: 403 as const,
  body: Object.freeze({
    error: Object.freeze({
      message: "Reactivate your workspace plan to invite members",
      code: "FORBIDDEN",
    }),
  }),
});

const paidPurchasePlanRequired = Object.freeze({
  status: 403 as const,
  body: Object.freeze({
    error: Object.freeze({
      message: "Upgrade your workspace plan to purchase a member package",
      code: "FORBIDDEN",
    }),
  }),
});

function invitationPurchasePlanRejection(
  capabilities: {
    readonly planKey: string;
    readonly status: "active" | "suspended";
  } | null,
) {
  if (capabilities?.status !== "active") {
    return activePlanRequired;
  }
  if (capabilities.planKey === FREE_PLAN_KEY) {
    return paidPurchasePlanRequired;
  }
  return null;
}

const INVITATION_CONFLICT_ERRORS = {
  already_accepted: {
    code: "INVITATION_ALREADY_ACCEPTED",
    message: "The invitation has already been accepted",
  },
  unavailable: {
    code: "INVITATION_UNAVAILABLE",
    message: "This invitation is no longer available.",
  },
  already_member: {
    code: "INVITEE_ALREADY_MEMBER",
    message: "This person is already a member.",
  },
  already_invited: {
    code: "INVITATION_ALREADY_EXISTS",
    message: "This person already has a pending invitation.",
  },
} as const;

function invitationConflictError(
  reason: keyof typeof INVITATION_CONFLICT_ERRORS,
) {
  return {
    status: 409 as const,
    body: { error: INVITATION_CONFLICT_ERRORS[reason] },
  };
}

function withInvitationWriteRateLimit<T>(
  handler$: Command<Promise<T>, [AbortSignal]>,
  error: { readonly code: string; readonly message: string },
) {
  return command(async ({ set }, signal: AbortSignal) => {
    const result = await settle(set(handler$, signal), signal);
    if (result.ok) {
      return result.value;
    }
    // A paid revoke first checks Clerk membership and invitation state before it can refund.
    const limit =
      result.error instanceof BillingClerkReadRateLimitError
        ? result.error
        : clerkRateLimit(result.error);
    if (!limit) {
      throw result.error;
    }
    set(setResHeader$, "Retry-After", String(limit.retryAfterSeconds));
    set(setResHeader$, "Cache-Control", "no-store");
    return { status: 429 as const, body: { error } };
  });
}

type InvitationPurchaseErrorReason =
  | UsagePackInvitationPurchaseConflictReason
  | "preview_expired"
  | "preview_invalid"
  | "purchase_not_found"
  | "subscription_not_found";

interface InvitationPurchaseErrorDefinition {
  readonly status: 400 | 404 | 409;
  readonly code: string;
  readonly message: string;
}

const INVITATION_PURCHASE_ERRORS = {
  billing_period_ending: {
    status: 409,
    code: "INVITATION_PURCHASE_BILLING_PERIOD_ENDING",
    message:
      "This billing period is ending too soon to complete the purchase. Try again after it renews.",
  },
  billing_state_changed: {
    status: 409,
    code: "INVITATION_PURCHASE_BILLING_STATE_CHANGED",
    message:
      "Billing changed while this invitation was being purchased. Review the invitation and try again.",
  },
  invitee_unavailable: {
    status: 409,
    code: "INVITATION_PURCHASE_INVITEE_UNAVAILABLE",
    message: "This person is already a member or has a pending invitation.",
  },
  no_credits: {
    status: 409,
    code: "INVITATION_PURCHASE_NO_CREDITS",
    message:
      "This purchase would not add any credits. Choose a larger member package or try again after renewal.",
  },
  payment_method_changed: {
    status: 409,
    code: "INVITATION_PURCHASE_PAYMENT_METHOD_CHANGED",
    message: "Your payment method changed. Review the invitation again.",
  },
  preview_expired: {
    status: 400,
    code: "INVITATION_PURCHASE_PREVIEW_EXPIRED",
    message:
      "This invitation purchase preview expired. Review the invitation again.",
  },
  preview_invalid: {
    status: 409,
    code: "INVITATION_PURCHASE_PREVIEW_INVALID",
    message:
      "This invitation purchase preview is no longer valid. Review the invitation again.",
  },
  purchase_in_progress: {
    status: 409,
    code: "INVITATION_PURCHASE_IN_PROGRESS",
    message:
      "Another purchase for this invitation is already in progress. Wait a moment and try again.",
  },
  purchase_inactive: {
    status: 409,
    code: "INVITATION_PURCHASE_INACTIVE",
    message:
      "This invitation purchase is no longer active. Review the invitation again.",
  },
  purchase_not_found: {
    status: 404,
    code: "INVITATION_PURCHASE_NOT_FOUND",
    message:
      "Invitation purchase not found. Review the invitation and try again.",
  },
  subscription_canceling: {
    status: 409,
    code: "INVITATION_PURCHASE_SUBSCRIPTION_CANCELING",
    message: "Restore your subscription before purchasing a member package.",
  },
  subscription_changed: {
    status: 409,
    code: "INVITATION_PURCHASE_SUBSCRIPTION_CHANGED",
    message:
      "Your usage pack subscription changed. Review the invitation again.",
  },
  subscription_not_found: {
    status: 404,
    code: "INVITATION_PURCHASE_SUBSCRIPTION_NOT_FOUND",
    message:
      "Usage pack subscription not found. Review your billing settings and try again.",
  },
  subscription_unavailable: {
    status: 409,
    code: "INVITATION_PURCHASE_SUBSCRIPTION_UNAVAILABLE",
    message:
      "Your usage pack subscription is no longer available. Review your billing settings and try again.",
  },
} satisfies Readonly<
  Record<InvitationPurchaseErrorReason, InvitationPurchaseErrorDefinition>
>;

function invitationPurchaseError(args: {
  readonly phase: "preview" | "confirm";
  readonly reason: InvitationPurchaseErrorReason;
  readonly orgId: string;
  readonly purchaseId?: string;
  readonly usagePackUsd?: UsagePackUsd;
  readonly role?: OrgRole;
  readonly diagnostics?: Readonly<
    Record<string, string | number | boolean | null>
  >;
}) {
  const error = INVITATION_PURCHASE_ERRORS[args.reason];
  log.debug("Usage pack invitation purchase rejected", {
    ...args.diagnostics,
    type: "usage_pack_invitation_purchase_rejected",
    phase: args.phase,
    reason: args.reason,
    errorCode: error.code,
    orgId: args.orgId,
    ...(args.purchaseId ? { purchaseId: args.purchaseId } : {}),
    ...(args.usagePackUsd ? { usagePackUsd: args.usagePackUsd } : {}),
    ...(args.role ? { role: args.role } : {}),
  });
  return {
    status: error.status,
    body: {
      error: {
        message: error.message,
        code: error.code,
      },
    },
  };
}

// Charge the attempt before asking Clerk to send. Revocation and an uncertain
// provider response must not release a slot that may already have sent mail.
const consumeFreeMemberInvitation$ = command(
  async ({ set }, userId: string, limit: number, signal: AbortSignal) => {
    if (limit < 1) {
      return false;
    }
    const [reserved] = await set(writeDb$)
      .insert(users)
      .values({ id: userId, freeMemberInvitationAttempts: 1 })
      .onConflictDoUpdate({
        target: users.id,
        set: {
          freeMemberInvitationAttempts: sql`${users.freeMemberInvitationAttempts} + 1`,
          updatedAt: nowDate(),
        },
        setWhere: lt(users.freeMemberInvitationAttempts, limit),
      })
      .returning({ id: users.id });
    signal.throwIfAborted();
    return reserved !== undefined;
  },
);

const inviteBody$ = bodyResultOf(orgInviteContract.invite);

const inviteInner$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);
  if (auth.orgRole !== "admin") {
    return adminRequired;
  }

  const body = await get(inviteBody$);
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }

  const capabilities = await set(invitationPlanState$, auth.orgId, signal);
  signal.throwIfAborted();
  if (capabilities?.status !== "active") {
    return activePlanRequired;
  }
  const isFreePlan = capabilities.planKey === FREE_PLAN_KEY;
  // Older billing writers may omit the limit on bootstrap or retain the
  // previous tier's value across a plan change during a rolling release.
  const limit = isFreePlan
    ? (capabilities.memberInvitationLifetimeLimit ??
      ORG_PLAN_ENTITLEMENT_TIER_VALUES[FREE_PLAN_KEY]
        .memberInvitationLifetimeLimit)
    : null;
  if (
    limit !== null &&
    !(await set(consumeFreeMemberInvitation$, auth.userId, limit, signal))
  ) {
    return {
      status: 403 as const,
      body: {
        error: {
          code: "INVITATION_LIMIT_REACHED",
          message: `You have used all ${limit} member invitation attempts on the free plan. Upgrade your workspace plan to invite more people.`,
        },
      },
    };
  }

  const client = get(clerk$);
  const rewardClaim = isFreePlan
    ? null
    : await set(
        prepareGetStartedInvitation$,
        { orgId: auth.orgId, userId: auth.userId },
        signal,
      );
  signal.throwIfAborted();
  const invitationResult = await settle(
    client.organizations.createOrganizationInvitation({
      organizationId: auth.orgId,
      emailAddress: body.data.email,
      inviterUserId: auth.userId,
      role: body.data.role === "admin" ? "org:admin" : "org:member",
      redirectUrl: env("APP_URL"),
      ...(rewardClaim && {
        privateMetadata: { getStartedClaimId: rewardClaim.id },
      }),
    }),
    signal,
  );
  if (!invitationResult.ok) {
    const conflictReason = clerkOrganizationInvitationConflict(
      invitationResult.error,
    );
    if (rewardClaim) {
      await set(
        invalidateGetStartedInvitationClaim$,
        {
          claimId: rewardClaim.id,
          reason: conflictReason
            ? "invitee_unavailable"
            : "invitation_create_failed",
        },
        signal,
      );
      signal.throwIfAborted();
    }
    if (conflictReason) {
      return invitationConflictError(conflictReason);
    }
    if (isClerkInvitationEmailFormatError(invitationResult.error)) {
      return badRequestMessage("Enter a valid email address.");
    }
    throw invitationResult.error;
  }
  if (rewardClaim) {
    const marketingRewardEventId = await set(
      linkGetStartedInvitation$,
      rewardClaim.id,
      invitationResult.value.id,
      signal,
    );
    if (marketingRewardEventId) {
      waitUntil(
        set(
          deliverMarketingRewardEvents$,
          { jobId: marketingRewardEventId, handlerVersion: 3 },
          signal,
        ),
      );
    }
    signal.throwIfAborted();
  }

  return {
    status: 200 as const,
    body: { message: `Invitation sent to ${body.data.email}` },
  };
});

const revokeBody$ = bodyResultOf(orgInviteContract.revoke);

const revokeInner$ = command(async ({ get, set }, signal: AbortSignal) => {
  const { orgId, orgRole } = get(organizationAuthContext$);
  if (orgRole !== "admin") {
    return adminRequired;
  }

  const body = await get(revokeBody$);
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }

  const { invitationId } = body.data;
  const result = await set(
    revokeUsagePackInvitationPurchase$,
    { orgId, invitationId },
    signal,
  );
  signal.throwIfAborted();
  if (result.status !== "not_found" && result.marketingRewardEventId) {
    waitUntil(
      set(
        deliverMarketingRewardEvents$,
        { jobId: result.marketingRewardEventId, handlerVersion: 3 },
        signal,
      ),
    );
  }
  if (result.status === "accepted") {
    return invitationConflictError("already_accepted");
  }
  if (result.status === "not_found") {
    // Legacy invitations are owned by Clerk.
    const revoked = await settle(
      get(clerk$).organizations.revokeOrganizationInvitation({
        organizationId: orgId,
        invitationId,
      }),
      signal,
    );
    if (!revoked.ok) {
      if (!isClerkInvitationNotPending(revoked.error)) {
        throw revoked.error;
      }
      const invitation = await readClerkInvitationAuthority(
        orgId,
        invitationId,
        signal,
      );
      if (invitation?.status === "accepted") {
        return invitationConflictError("already_accepted");
      }
      if (!invitation || invitation.status === "expired") {
        return invitationConflictError("unavailable");
      }
      if (invitation.status !== "revoked") {
        return conflict(
          "Could not confirm the invitation status. Refresh the member list and try again.",
        );
      }
    }
  }

  const marketingRewardEventId = await set(
    revokeGetStartedInvitation$,
    { orgId, invitationId },
    signal,
  );
  signal.throwIfAborted();
  if (marketingRewardEventId) {
    waitUntil(
      set(
        deliverMarketingRewardEvents$,
        { jobId: marketingRewardEventId, handlerVersion: 3 },
        signal,
      ),
    );
  }
  return {
    status: 200 as const,
    body: {
      message:
        result.status === "revoked"
          ? "Invitation revoked and refund initiated"
          : "Invitation revoked",
    },
  };
});

const invitationPlanState$ = command(
  async (
    { set },
    orgId: string,
    signal: AbortSignal,
  ): Promise<{
    readonly planKey: string;
    readonly memberInvitationLifetimeLimit: number | null;
    readonly status: "active" | "suspended";
  } | null> => {
    const db = set(writeDb$);
    const [capabilities] = await db
      .select({
        planKey: orgPlanEntitlements.planKey,
        memberInvitationLifetimeLimit:
          orgPlanEntitlements.memberInvitationLifetimeLimit,
        status: orgPlanEntitlements.status,
        restrictedBuiltInModels: orgPlanEntitlements.restrictedBuiltInModels,
      })
      .from(orgPlanEntitlements)
      .where(eq(orgPlanEntitlements.orgId, orgId))
      .limit(1);
    signal.throwIfAborted();
    if (!capabilities) {
      const [org] = await db
        .select({ orgId: orgMetadata.orgId })
        .from(orgMetadata)
        .where(eq(orgMetadata.orgId, orgId))
        .limit(1);
      signal.throwIfAborted();
      if (org) {
        throw new Error(`Missing org plan entitlement for ${orgId}`);
      }
      return null;
    }
    if (capabilities.restrictedBuiltInModels === null) {
      throw new Error(
        `Unexpected NULL restricted_built_in_models for org plan entitlement ${orgId}`,
      );
    }
    return {
      planKey: capabilities.planKey,
      memberInvitationLifetimeLimit: capabilities.memberInvitationLifetimeLimit,
      status: runtimeStatusForEntitlement(capabilities.status),
    };
  },
);

const invitationPurchaseBilling$ = command(
  async ({ set }, orgId: string, signal: AbortSignal) => {
    const db = set(writeDb$);
    const [subscription] = await db
      .select({
        stripeCustomerId: usagePackSubscriptions.stripeCustomerId,
        stripeSubscriptionId: usagePackSubscriptions.stripeSubscriptionId,
      })
      .from(usagePackSubscriptions)
      .where(
        and(
          eq(usagePackSubscriptions.orgId, orgId),
          isNotNull(usagePackSubscriptions.stripeSubscriptionId),
          notInArray(usagePackSubscriptions.subscriptionStatus, [
            "canceled",
            "incomplete_expired",
            "invalid",
          ]),
        ),
      )
      .orderBy(desc(usagePackSubscriptions.updatedAt))
      .limit(1);
    signal.throwIfAborted();
    return subscription?.stripeSubscriptionId
      ? {
          stripeCustomerId: subscription.stripeCustomerId,
          stripeSubscriptionId: subscription.stripeSubscriptionId,
        }
      : null;
  },
);

const purchasePreviewBody$ = bodyResultOf(orgInviteContract.previewPurchase);

const purchasePreviewInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    if (auth.orgRole !== "admin") {
      return adminRequired;
    }
    if (!optionalEnv("STRIPE_SECRET_KEY")) {
      return providerUnavailable("Billing not configured");
    }
    signal.throwIfAborted();
    const planRejection = invitationPurchasePlanRejection(
      await set(invitationPlanState$, auth.orgId, signal),
    );
    if (planRejection) {
      return planRejection;
    }
    signal.throwIfAborted();
    const body = await get(purchasePreviewBody$);
    signal.throwIfAborted();
    if (!body.ok) {
      return body.response;
    }
    const previewEnabled = body.data.supportsInAppPreview === true;
    if (
      previewEnabled &&
      (!body.data.returnUrl || !billingRedirectAllowed(body.data.returnUrl))
    ) {
      return badRequestMessage(
        "returnUrl must match the platform origin for in-app billing",
      );
    }
    const result = await set(
      createUsagePackInvitationPreview$,
      {
        orgId: auth.orgId,
        inviterUserId: auth.userId,
        email: body.data.email,
        role: body.data.role,
        usagePackUsd: body.data.usagePackUsd,
      },
      signal,
    );
    signal.throwIfAborted();
    signal.throwIfAborted();
    if (result.status === "not_found") {
      return invitationPurchaseError({
        phase: "preview",
        reason: "subscription_not_found",
        orgId: auth.orgId,
        usagePackUsd: body.data.usagePackUsd,
        role: body.data.role,
      });
    }
    if (result.status === "conflict") {
      return invitationPurchaseError({
        phase: "preview",
        reason: result.reason,
        orgId: auth.orgId,
        usagePackUsd: body.data.usagePackUsd,
        role: body.data.role,
        diagnostics: result.diagnostics,
      });
    }
    if (previewEnabled && body.data.returnUrl) {
      const billing = await set(invitationPurchaseBilling$, auth.orgId, signal);
      signal.throwIfAborted();
      if (!billing) {
        return invitationPurchaseError({
          phase: "preview",
          reason: "subscription_not_found",
          orgId: auth.orgId,
          purchaseId: result.preview.purchaseId,
          usagePackUsd: body.data.usagePackUsd,
          role: body.data.role,
        });
      }
      const route = await routeBillingPurchasePreview(
        {
          stripe: getStripeClient(),
          orgId: auth.orgId,
          customerId: billing.stripeCustomerId,
          subscriptionId: billing.stripeSubscriptionId,
          operation: "usage_pack_invitation",
          operationId: result.preview.purchaseId,
          returnUrl: body.data.returnUrl,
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
  },
);

const activeInvitationUsagePackBillingContext$ = computed(async (get) => {
  const db = get(db$);
  const orgId = get(organizationAuthContext$).orgId;
  const [subscription] = await db
    .select({
      usagePackSubscriptionId: usagePackSubscriptions.id,
      stripeCustomerId: usagePackSubscriptions.stripeCustomerId,
      stripeSubscriptionId: usagePackSubscriptions.stripeSubscriptionId,
    })
    .from(usagePackSubscriptions)
    .where(
      and(
        eq(usagePackSubscriptions.orgId, orgId),
        isNotNull(usagePackSubscriptions.stripeSubscriptionId),
        notInArray(usagePackSubscriptions.subscriptionStatus, [
          ...TERMINAL_USAGE_PACK_SUBSCRIPTION_STATUSES,
        ]),
      ),
    )
    .orderBy(desc(usagePackSubscriptions.updatedAt))
    .limit(1);
  return subscription?.stripeSubscriptionId
    ? {
        usagePackSubscriptionId: subscription.usagePackSubscriptionId,
        stripeCustomerId: subscription.stripeCustomerId,
        stripeSubscriptionId: subscription.stripeSubscriptionId,
      }
    : null;
});

const revalidateInvitationPurchasePreview$ = command(
  async (
    { get },
    args: {
      readonly orgId: string;
      readonly purchaseId: string;
      readonly token: string;
    },
    signal: AbortSignal,
  ): Promise<
    | {
        readonly kind: "continue";
        readonly paymentMethod?: BillingPurchasePaymentMethod;
      }
    | { readonly kind: "invalid_preview" }
  > => {
    const preview = parseBillingPaymentMethodPreviewToken(args.token);
    const billing = await get(activeInvitationUsagePackBillingContext$);
    signal.throwIfAborted();
    if (
      !preview ||
      !billing ||
      preview.operation !== "usage_pack_invitation" ||
      preview.operationId !== args.purchaseId ||
      preview.orgId !== args.orgId ||
      preview.customerId !== billing.stripeCustomerId ||
      preview.subscriptionId !== billing.stripeSubscriptionId ||
      new Date(preview.expiresAt) <= nowDate()
    ) {
      return { kind: "invalid_preview" };
    }
    const revalidated = await revalidateBillingPurchase(
      {
        stripe: getStripeClient(),
        orgId: args.orgId,
        customerId: preview.customerId,
        subscriptionId: preview.subscriptionId,
        paymentMethodId: preview.paymentMethodId,
        operation: preview.operation,
        operationId: preview.operationId,
        returnUrl: preview.returnUrl,
      },
      signal,
    );
    if (revalidated.kind === "invalid_preview") {
      return { kind: "invalid_preview" };
    }
    return revalidated.kind === "hosted_invoice"
      ? { kind: "continue" }
      : { kind: "continue", paymentMethod: revalidated };
  },
);

const purchaseConfirmInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    if (auth.orgRole !== "admin") {
      return adminRequired;
    }
    if (!optionalEnv("STRIPE_SECRET_KEY")) {
      return providerUnavailable("Billing not configured");
    }
    signal.throwIfAborted();
    const capabilities = await set(invitationPlanState$, auth.orgId, signal);
    signal.throwIfAborted();
    const planRejection = invitationPurchasePlanRejection(capabilities);
    if (planRejection) {
      return planRejection;
    }
    const body = await get(bodyResultOf(orgInviteContract.confirmPurchase));
    signal.throwIfAborted();
    if (!body.ok) {
      return body.response;
    }
    const { purchaseId } = get(pathParamsOf(orgInviteContract.confirmPurchase));
    let paymentMethod: BillingPurchasePaymentMethod | undefined;
    if (body.data.paymentMethodPreviewToken) {
      const revalidated = await set(
        revalidateInvitationPurchasePreview$,
        {
          orgId: auth.orgId,
          purchaseId,
          token: body.data.paymentMethodPreviewToken,
        },
        signal,
      );
      if (revalidated.kind === "invalid_preview") {
        return invitationPurchaseError({
          phase: "confirm",
          reason: "preview_invalid",
          orgId: auth.orgId,
          purchaseId,
        });
      }
      paymentMethod = revalidated.paymentMethod;
    }
    const result = await set(
      confirmUsagePackInvitationPurchase$,
      { orgId: auth.orgId, purchaseId, paymentMethod },
      signal,
    );
    signal.throwIfAborted();
    if (result.status === "confirmed" && result.marketingRewardEventId) {
      waitUntil(
        set(
          deliverMarketingRewardEvents$,
          { jobId: result.marketingRewardEventId, handlerVersion: 3 },
          signal,
        ),
      );
    }
    if (result.status === "not_found") {
      return invitationPurchaseError({
        phase: "confirm",
        reason: "purchase_not_found",
        orgId: auth.orgId,
        purchaseId,
      });
    }
    if (result.status === "expired") {
      return invitationPurchaseError({
        phase: "confirm",
        reason: "preview_expired",
        orgId: auth.orgId,
        purchaseId,
      });
    }
    if (result.status === "conflict") {
      return invitationPurchaseError({
        phase: "confirm",
        reason: result.reason,
        orgId: auth.orgId,
        purchaseId,
        diagnostics: result.diagnostics,
      });
    }
    if (result.status === "pending_payment") {
      return {
        status: 200 as const,
        body: {
          status: "pending_payment" as const,
          hostedInvoiceUrl: result.hostedInvoiceUrl,
        },
      };
    }
    return {
      status: 200 as const,
      body: { message: "Invitation purchased and sent" },
    };
  },
);

export const orgInviteRoutes: readonly RouteEntry[] = [
  {
    route: orgInviteContract.invite,
    handler: authRoute(
      { requireOrganization: true, missingOrganizationStatus: 401 },
      withInvitationWriteRateLimit(inviteInner$, {
        code: "INVITATION_SEND_RATE_LIMITED",
        message:
          "Too many invitation requests. Try sending the invitation again later.",
      }),
    ),
  },
  {
    route: orgInviteContract.revoke,
    handler: authRoute(
      { requireOrganization: true, missingOrganizationStatus: 401 },
      withInvitationWriteRateLimit(revokeInner$, {
        code: "INVITATION_REVOKE_RATE_LIMITED",
        message:
          "Too many invitation requests. Try revoking the invitation again later.",
      }),
    ),
  },
  {
    route: orgInviteContract.previewPurchase,
    handler: authRoute(
      { requireOrganization: true, missingOrganizationStatus: 401 },
      withBillingClerkRateLimit(purchasePreviewInner$),
    ),
  },
  {
    route: orgInviteContract.confirmPurchase,
    handler: authRoute(
      { requireOrganization: true, missingOrganizationStatus: 401 },
      withBillingClerkRateLimit(purchaseConfirmInner$),
    ),
  },
];
