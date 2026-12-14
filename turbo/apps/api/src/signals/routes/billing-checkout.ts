import { isFeatureEnabled } from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { createUserFeatureSwitchContext } from "../services/feature-switches.service";
import { command, type Command } from "ccstate";
import {
  billingCheckoutCompletionContract,
  billingUsagePackCatalogContract,
  billingUsagePackCheckoutContract,
  billingUsagePackManagementContract,
  billingUsagePackMigrationContract,
  type MemberUsagePack,
  type UsagePackCatalogItem,
} from "@okouai/api-contracts/contracts/billing";
import {
  hasPaidMemberUsagePack,
  PAID_USAGE_PACK_REQUIRED_MESSAGE,
} from "@okouai/api-contracts/validators/billing";
import { orgMetadata } from "@okouai/db/schema/org-metadata";
import { eq } from "drizzle-orm";

import { optionalEnv } from "../../lib/env";
import { billingRedirectAllowed } from "../../lib/billing-redirect";
import {
  badRequestMessage,
  conflict,
  notFound,
  providerUnavailable,
} from "../../lib/error";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { bodyResultOf, pathParamsOf, queryOf } from "../context/request";
import {
  clerk$,
  createClerkReadContext,
  type ClerkClient,
} from "../external/clerk";
import { db$ } from "../external/db";
import {
  activeUsagePackPlanPriceId,
  activeUsagePackPriceId,
  completeCheckoutSession$,
  checkoutTierConflictMessage,
  checkoutWouldReplaceWithSameOrLowerTier,
  isSameTierPlanGrant,
} from "../services/billing-checkout.service";
import {
  confirmUsagePackPurchase$,
  loadUsagePackCatalog,
  teamBasePriceUsd$,
  startUsagePackPurchase$,
  type UsagePackCheckoutAllocation,
} from "../services/usage-pack-subscription.service";
import {
  revalidateUsagePackPaymentPreview$,
  routeUsagePackPaymentPreview$,
  type BillingPurchasePaymentMethod,
} from "../services/billing-payment-method.service";
import {
  confirmUsagePackAllocationChange$,
  prepareUsagePackChangeConfirmation$,
  repairUsagePackConfigurationBeforeConfirmation$,
  getUsagePackManagement$,
  usagePackManagement$,
  previewUsagePackAllocationChange$,
} from "../services/usage-pack-allocation-change.service";
import {
  confirmUsagePackSubscriptionChange$,
  previewUsagePackSubscriptionChange$,
  type UsagePackSubscriptionChangePreviewResult,
  type UsagePackSubscriptionChangeConfirmResult,
} from "../services/usage-pack-plan-change.service";
import {
  confirmUsagePackSubscriptionMigration$,
  confirmUsagePackSubscriptionMigrationRevision$,
  getUsagePackMigrationState$,
  previewUsagePackSubscriptionMigration$,
  previewUsagePackSubscriptionMigrationRevision$,
  type UsagePackMigrationOwner,
} from "../services/usage-pack-subscription-migration.service";
import {
  loadBillingOrganizationDirectory,
  loadBillingOrganizationMemberships,
} from "../services/billing-clerk-directory.service";
import { reconcilePaidStripeInvoice$ } from "../services/webhooks-stripe.service";
import type { RouteEntry } from "../route-entry";
import { withBillingClerkRateLimit } from "./billing-clerk-rate-limit";

const adminRequired = Object.freeze({
  status: 403 as const,
  body: Object.freeze({
    error: Object.freeze({
      message: "Only org admins can manage billing",
      code: "FORBIDDEN",
    }),
  }),
});

const USAGE_PACK_PLAN_ENDING_MESSAGE =
  "Your Plan is scheduled to end before this usage pack change can take effect. Restore your Plan first, then try again.";

type UsagePackSubscriptionChangeResult =
  | UsagePackSubscriptionChangePreviewResult
  | UsagePackSubscriptionChangeConfirmResult;
type UsagePackSubscriptionChangeConflictResult = Extract<
  UsagePackSubscriptionChangeResult,
  { readonly status: "plan_ending" | "conflict" }
>;
const USAGE_PACK_SUBSCRIPTION_CHANGE_CONFLICT_MESSAGES = {
  plan_ending: USAGE_PACK_PLAN_ENDING_MESSAGE,
  conflict: "Another usage pack billing change is in progress",
} satisfies Readonly<
  Record<UsagePackSubscriptionChangeConflictResult["status"], string>
>;

function isUsagePackSubscriptionChangeConflict(
  result: UsagePackSubscriptionChangeResult,
): result is UsagePackSubscriptionChangeConflictResult {
  return result.status === "plan_ending" || result.status === "conflict";
}

function memberUsagePackIdsMatch(
  selections: readonly MemberUsagePack[],
  expectedMemberIds: readonly string[],
): boolean {
  const selectedMemberIds = new Set(
    selections.map((selection) => {
      return selection.memberId;
    }),
  );
  return (
    selectedMemberIds.size === selections.length &&
    selectedMemberIds.size === expectedMemberIds.length &&
    expectedMemberIds.every((memberId) => {
      return selectedMemberIds.has(memberId);
    })
  );
}

function checkoutRedirectsAllowed(
  successUrl: string,
  cancelUrl: string,
): boolean {
  return (
    billingRedirectAllowed(successUrl) && billingRedirectAllowed(cancelUrl)
  );
}

function billingPreviewReturnUrlAllowed(
  previewEnabled: boolean,
  returnUrl: string | undefined,
): boolean {
  return (
    !previewEnabled ||
    (returnUrl !== undefined && billingRedirectAllowed(returnUrl))
  );
}

async function validateUsagePackSubscriptionMembers(
  args: {
    readonly clerk: ClerkClient;
    readonly orgId: string;
    readonly memberUsagePacks: readonly MemberUsagePack[];
    readonly allocatedMemberIds: readonly string[];
  },
  signal: AbortSignal,
): Promise<"valid" | "members_changed"> {
  const allocatedMemberIds = new Set(args.allocatedMemberIds);
  const addsMember = args.memberUsagePacks.some((selection) => {
    return !allocatedMemberIds.has(selection.memberId);
  });
  if (!addsMember) {
    return "valid";
  }
  const memberships = await loadBillingOrganizationMemberships(
    args.clerk,
    args.orgId,
    createClerkReadContext(),
    signal,
  );
  signal.throwIfAborted();
  const activeMemberIds = memberships.map((membership) => {
    const memberId = membership.publicUserData?.userId;
    if (!memberId) {
      throw new Error("Clerk organization membership is missing its user ID");
    }
    return memberId;
  });
  return memberUsagePackIdsMatch(args.memberUsagePacks, activeMemberIds)
    ? "valid"
    : "members_changed";
}

function stripeBillingRoute(
  handler: Command<Promise<unknown>, [AbortSignal]>,
): Command<Promise<unknown>, [AbortSignal]> {
  const authed = authRoute(
    { requireOrganization: true, missingOrganizationStatus: 401 },
    handler,
  );
  return command(async ({ set }, signal: AbortSignal) => {
    if (!optionalEnv("STRIPE_SECRET_KEY")) {
      return providerUnavailable("Billing not configured");
    }
    return await set(authed, signal);
  });
}

interface UsagePackMembership {
  readonly publicUserData?: { readonly userId?: string | null } | null;
}

interface UsagePackInvitation {
  readonly id: string;
}

interface UsagePackMigrationInvitation extends UsagePackInvitation {
  readonly emailAddress: string;
  readonly role: string;
}

function usagePackMigrationOwners(
  memberships: readonly UsagePackMembership[],
  invitations: readonly UsagePackMigrationInvitation[],
  inviterUserId: string,
): readonly UsagePackMigrationOwner[] {
  return [
    ...memberships.map((membership): UsagePackMigrationOwner => {
      const userId = membership.publicUserData?.userId;
      if (!userId) {
        throw new Error("Clerk organization membership is missing its user ID");
      }
      return { userId };
    }),
    ...invitations.map((invitation): UsagePackMigrationOwner => {
      return {
        invitationId: invitation.id,
        normalizedEmail: invitation.emailAddress.trim().toLowerCase(),
        role:
          invitation.role === "org:admin" || invitation.role === "admin"
            ? "admin"
            : "member",
        inviterUserId,
      };
    }),
  ];
}

async function loadUsagePackMigrationOwners(
  clerk: ClerkClient,
  orgId: string,
  inviterUserId: string,
  signal: AbortSignal,
): Promise<readonly UsagePackMigrationOwner[]> {
  const { memberships, invitations } = await loadBillingOrganizationDirectory(
    clerk,
    orgId,
    signal,
  );
  signal.throwIfAborted();
  return usagePackMigrationOwners(memberships, invitations, inviterUserId);
}

function usagePackCheckoutAllocations(
  selections: readonly MemberUsagePack[],
  memberships: readonly UsagePackMembership[],
  invitations: readonly UsagePackInvitation[],
  catalog: readonly UsagePackCatalogItem[],
): readonly UsagePackCheckoutAllocation[] | null {
  const memberIds = memberships.map((membership) => {
    const memberId = membership.publicUserData?.userId;
    if (!memberId) {
      throw new Error("Clerk organization membership is missing its user ID");
    }
    return memberId;
  });
  const invitationIds = invitations.map((invitation) => {
    return invitation.id;
  });
  if (!memberUsagePackIdsMatch(selections, [...memberIds, ...invitationIds])) {
    return null;
  }

  const memberIdSet = new Set(memberIds);
  const invitationIdSet = new Set(invitationIds);
  const catalogSelections = new Set(
    catalog.map((item) => {
      return item.usagePackUsd;
    }),
  );
  return selections.flatMap(
    (selection): readonly UsagePackCheckoutAllocation[] => {
      if (selection.usagePackUsd === 0) {
        return [];
      }
      if (!catalogSelections.has(selection.usagePackUsd)) {
        throw new Error(
          `Usage pack $${selection.usagePackUsd} is missing from the catalog`,
        );
      }
      const stripePriceId = activeUsagePackPriceId(selection.usagePackUsd);
      if (!stripePriceId) {
        throw new Error(
          `Usage pack $${selection.usagePackUsd} Price is not configured`,
        );
      }
      if (memberIdSet.has(selection.memberId)) {
        return [
          {
            usagePackUsd: selection.usagePackUsd,
            stripePriceId,
            userId: selection.memberId,
          },
        ];
      }
      if (!invitationIdSet.has(selection.memberId)) {
        throw new Error(
          `Usage pack owner ${selection.memberId} is no longer eligible`,
        );
      }
      return [
        {
          usagePackUsd: selection.usagePackUsd,
          stripePriceId,
          invitationId: selection.memberId,
        },
      ];
    },
  );
}

async function loadUsagePackCheckoutAllocations(
  args: {
    readonly clerk: ClerkClient;
    readonly orgId: string;
    readonly selections: readonly MemberUsagePack[];
  },
  signal: AbortSignal,
): Promise<readonly UsagePackCheckoutAllocation[] | null> {
  const catalog = await loadUsagePackCatalog();
  signal.throwIfAborted();
  const { memberships, invitations } = await loadBillingOrganizationDirectory(
    args.clerk,
    args.orgId,
    signal,
  );
  signal.throwIfAborted();
  return usagePackCheckoutAllocations(
    args.selections,
    memberships,
    invitations,
    catalog,
  );
}

function hasActiveLegacyPlanSubscription(
  metadata:
    | {
        readonly tier: string | null;
        readonly stripeSubscriptionId: string | null;
        readonly subscriptionStatus: string | null;
      }
    | undefined,
): boolean {
  return Boolean(
    metadata?.stripeSubscriptionId &&
    metadata.subscriptionStatus === "active" &&
    (metadata.tier === "pro" || metadata.tier === "team"),
  );
}

const confirmUsagePackPurchaseForOrg$ = command(
  async (
    { set },
    orgId: string,
    userId: string,
    previewToken: string,
    signal: AbortSignal,
  ) => {
    signal.throwIfAborted();
    const result = await set(
      confirmUsagePackPurchase$,
      orgId,
      userId,
      previewToken,
      signal,
    );
    signal.throwIfAborted();
    if (result.status === "invalid_preview") {
      return conflict("Usage pack purchase preview is no longer valid");
    }
    if (result.paidInvoice) {
      const reconciledOrgId = await set(
        reconcilePaidStripeInvoice$,
        result.paidInvoice,
        signal,
      );
      signal.throwIfAborted();
      if (reconciledOrgId !== orgId) {
        throw new Error(
          `Paid usage pack purchase invoice ${result.paidInvoice.id} did not reconcile to org ${orgId}`,
        );
      }
    }
    return {
      status: 200 as const,
      body: result.response,
    };
  },
);

const purchaseFeatures$ = createUserFeatureSwitchContext(
  organizationAuthContext$,
);

function invalidPromotion(code: string | undefined, enabled: boolean) {
  return !!code && !enabled;
}

const subscriptionPromotionsEnabled$ = command(
  async ({ get }, previewEnabled: boolean) => {
    return (
      previewEnabled &&
      isFeatureEnabled(
        FeatureSwitchKey.SubscriptionPromotionCodes,
        await get(purchaseFeatures$),
      )
    );
  },
);

const usagePackCheckoutAuthed$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    if (auth.orgRole !== "admin") {
      return adminRequired;
    }

    const bodyResult = await get(
      bodyResultOf(billingUsagePackCheckoutContract.create),
    );
    signal.throwIfAborted();
    if (!bodyResult.ok) {
      return bodyResult.response;
    }
    const body = bodyResult.data;
    if (!hasPaidMemberUsagePack(body.memberUsagePacks)) {
      return badRequestMessage(PAID_USAGE_PACK_REQUIRED_MESSAGE);
    }
    if (body.previewToken) {
      if (body.promotionCode) {
        return badRequestMessage(
          "Apply the code before confirming the preview",
        );
      }
      return await set(
        confirmUsagePackPurchaseForOrg$,
        auth.orgId,
        auth.userId,
        body.previewToken,
        signal,
      );
    }

    const db = get(db$);
    signal.throwIfAborted();

    const previewEnabled = body.supportsInAppPreview === true;
    const clerk = get(clerk$);

    if (!checkoutRedirectsAllowed(body.successUrl, body.cancelUrl)) {
      return badRequestMessage(
        "successUrl and cancelUrl must match the platform origin",
      );
    }

    const planPriceId = activeUsagePackPlanPriceId(body.tier);
    if (!planPriceId) {
      return badRequestMessage(
        `Usage pack plan price not configured for ${body.tier} tier`,
      );
    }

    const [metadata] = await db
      .select({
        tier: orgMetadata.tier,
        stripeSubscriptionId: orgMetadata.stripeSubscriptionId,
        subscriptionStatus: orgMetadata.subscriptionStatus,
      })
      .from(orgMetadata)
      .where(eq(orgMetadata.orgId, auth.orgId))
      .limit(1);
    signal.throwIfAborted();
    if (hasActiveLegacyPlanSubscription(metadata)) {
      return badRequestMessage(
        "Existing subscriptions must migrate before starting usage pack checkout",
      );
    }

    const allocations = await loadUsagePackCheckoutAllocations(
      {
        clerk,
        orgId: auth.orgId,
        selections: body.memberUsagePacks,
      },
      signal,
    );
    signal.throwIfAborted();
    if (!allocations) {
      return badRequestMessage(
        "Organization members changed; refresh billing and try again",
      );
    }

    if (
      !isSameTierPlanGrant(metadata, body.tier) &&
      checkoutWouldReplaceWithSameOrLowerTier({
        currentTier: metadata?.tier,
        targetTier: body.tier,
      })
    ) {
      return badRequestMessage(
        checkoutTierConflictMessage({
          currentTier: metadata?.tier,
          targetTier: body.tier,
        }),
      );
    }

    const promotionCodesEnabled = await set(
      subscriptionPromotionsEnabled$,
      previewEnabled,
    );
    signal.throwIfAborted();
    if (invalidPromotion(body.promotionCode, promotionCodesEnabled)) {
      return badRequestMessage("Promotion codes are unavailable");
    }
    const result = await set(
      startUsagePackPurchase$,
      {
        orgId: auth.orgId,
        tier: body.tier,
        planPriceId,
        allocations,
        successUrl: body.successUrl,
        cancelUrl: body.cancelUrl,
        promotionCodesEnabled,
        promotionCode: body.promotionCode,
        supportsInAppPreview: previewEnabled,
        sourceSubscriptionId: metadata?.stripeSubscriptionId ?? null,
      },
      signal,
    );
    signal.throwIfAborted();
    if (result.status === "invalid_promotion") {
      return badRequestMessage("This promotion code cannot be applied");
    }
    if (result.status === "conflict") {
      return conflict(
        "Another usage pack purchase changed concurrently; refresh billing and try again",
      );
    }
    return {
      status: 200 as const,
      body: result.status === "preview" ? result.preview : { url: result.url },
    };
  },
);

const usagePackCheckoutConfirmAuthed$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    if (auth.orgRole !== "admin") {
      return adminRequired;
    }
    const bodyResult = await get(
      bodyResultOf(billingUsagePackCheckoutContract.confirm),
    );
    signal.throwIfAborted();
    if (!bodyResult.ok) {
      return bodyResult.response;
    }
    return await set(
      confirmUsagePackPurchaseForOrg$,
      auth.orgId,
      auth.userId,
      bodyResult.data.previewToken,
      signal,
    );
  },
);

const usagePackCatalogAuthed$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    if (auth.orgRole !== "admin") {
      return adminRequired;
    }
    const [usagePacks, teamBasePriceUsd] = await Promise.all([
      loadUsagePackCatalog(),
      set(teamBasePriceUsd$, auth.orgId),
    ]);
    signal.throwIfAborted();
    return {
      status: 200 as const,
      body: {
        teamBasePriceUsd,
        usagePacks: [...usagePacks],
        supportsFreeMembers: true,
      },
    };
  },
);

const usagePackCatalog$ = stripeBillingRoute(usagePackCatalogAuthed$);
const usagePackCheckout$ = stripeBillingRoute(
  withBillingClerkRateLimit(usagePackCheckoutAuthed$),
);
const usagePackCheckoutConfirm$ = stripeBillingRoute(
  usagePackCheckoutConfirmAuthed$,
);

const usagePackManagementAccess$ = command(({ get }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);
  if (auth.orgRole !== "admin") {
    return { allowed: false as const, response: adminRequired };
  }
  signal.throwIfAborted();
  return { allowed: true as const, auth };
});

const usagePackManagementGetAuthed$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const access = set(usagePackManagementAccess$, signal);
    if (!access.allowed) {
      return access.response;
    }
    const management = await set(
      usagePackManagement$,
      access.auth.orgId,
      get(queryOf(billingUsagePackManagementContract.get)).pricing ===
        "renewal" && (await set(subscriptionPromotionsEnabled$, true)),
      signal,
    );
    signal.throwIfAborted();
    if (management === "pricing_unavailable") {
      return providerUnavailable("Stripe renewal preview unavailable");
    }
    if (!management) {
      return notFound("Usage pack subscription not found");
    }
    return { status: 200 as const, body: management };
  },
);

const usagePackChangePreviewAuthed$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const access = set(usagePackManagementAccess$, signal);
    if (!access.allowed) {
      return access.response;
    }
    const bodyResult = await get(
      bodyResultOf(billingUsagePackManagementContract.previewChange),
    );
    signal.throwIfAborted();
    if (!bodyResult.ok) {
      return bodyResult.response;
    }
    const previewEnabled = bodyResult.data.supportsInAppPreview === true;
    if (
      !billingPreviewReturnUrlAllowed(previewEnabled, bodyResult.data.returnUrl)
    ) {
      return badRequestMessage(
        "returnUrl must match the platform origin for in-app billing",
      );
    }
    const result = await set(
      previewUsagePackAllocationChange$,
      {
        orgId: access.auth.orgId,
        userId: bodyResult.data.memberId,
        targetUsagePackUsd: bodyResult.data.targetUsagePackUsd,
      },
      signal,
    );
    if (result.status === "not_found") {
      return notFound("Usage pack allocation not found");
    }
    if (result.status === "same_package") {
      return badRequestMessage("Member already has this usage pack");
    }
    if (result.status === "plan_ending") {
      return conflict(USAGE_PACK_PLAN_ENDING_MESSAGE);
    }
    if (result.status === "conflict") {
      return conflict("Another usage pack billing change is in progress");
    }
    if (
      result.preview.immediateAmountCents > 0 &&
      previewEnabled &&
      bodyResult.data.returnUrl
    ) {
      const route = await set(
        routeUsagePackPaymentPreview$,
        {
          orgId: access.auth.orgId,
          operation: "usage_pack_allocation",
          operationId: result.preview.changeId,
          returnUrl: bodyResult.data.returnUrl,
          useWriteDb: true,
        },
        signal,
      );
      if (route.kind === "not_found") {
        return notFound("Usage pack subscription not found");
      }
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

const usagePackChangeConfirmAuthed$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const access = set(usagePackManagementAccess$, signal);
    if (!access.allowed) {
      return access.response;
    }
    const bodyResult = await get(
      bodyResultOf(billingUsagePackManagementContract.confirmChange),
    );
    signal.throwIfAborted();
    if (!bodyResult.ok) {
      return bodyResult.response;
    }
    const { changeId } = get(
      pathParamsOf(billingUsagePackManagementContract.confirmChange),
    );
    let paymentMethod: BillingPurchasePaymentMethod | undefined;
    if (bodyResult.data.paymentMethodPreviewToken) {
      const revalidated = await set(
        revalidateUsagePackPaymentPreview$,
        {
          orgId: access.auth.orgId,
          operation: "usage_pack_allocation",
          operationId: changeId,
          token: bodyResult.data.paymentMethodPreviewToken,
          useWriteDb: true,
        },
        signal,
      );
      if (revalidated.kind === "invalid_preview") {
        return conflict("Usage pack change preview is no longer valid");
      }
      paymentMethod = revalidated.paymentMethod;
    }
    await set(
      repairUsagePackConfigurationBeforeConfirmation$,
      { orgId: access.auth.orgId, changeId },
      signal,
    );
    const prepared = await set(
      prepareUsagePackChangeConfirmation$,
      { orgId: access.auth.orgId, changeId },
      signal,
    );
    const result = await set(
      confirmUsagePackAllocationChange$,
      {
        orgId: access.auth.orgId,
        changeId,
        paymentMethod,
        prepared,
      },
      signal,
    );
    if (result.status === "not_found") {
      return notFound("Usage pack change not found");
    }
    if (result.status === "expired") {
      return badRequestMessage("Usage pack change preview expired");
    }
    if (result.status === "plan_ending") {
      return conflict(USAGE_PACK_PLAN_ENDING_MESSAGE);
    }
    if (result.status === "conflict") {
      return conflict("Usage pack allocation changed; create a new preview");
    }
    return { status: 200 as const, body: result.response };
  },
);

const usagePackMigrationGetAuthed$ = command(
  async ({ set }, signal: AbortSignal) => {
    const access = set(usagePackManagementAccess$, signal);
    if (!access.allowed) {
      return access.response;
    }
    signal.throwIfAborted();
    const result = await set(
      getUsagePackMigrationState$,
      access.auth.orgId,
      signal,
    );
    signal.throwIfAborted();
    if (result.status === "not_found") {
      return notFound("Legacy subscription migration is not available");
    }
    if (result.status === "conflict") {
      return conflict("Another subscription update is in progress");
    }
    return {
      status: 200 as const,
      body: result.state,
    };
  },
);

const usagePackMigrationPreviewAuthed$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const access = set(usagePackManagementAccess$, signal);
    if (!access.allowed) {
      return access.response;
    }
    const bodyResult = await get(
      bodyResultOf(billingUsagePackMigrationContract.preview),
    );
    signal.throwIfAborted();
    if (!bodyResult.ok) {
      return bodyResult.response;
    }
    const owners = await loadUsagePackMigrationOwners(
      get(clerk$),
      access.auth.orgId,
      access.auth.userId,
      signal,
    );
    const result = await set(
      previewUsagePackSubscriptionMigration$,
      {
        orgId: access.auth.orgId,
        targetTier: bodyResult.data.targetTier,
        memberUsagePacks: bodyResult.data.memberUsagePacks,
        owners,
      },
      signal,
    );
    if (result.status === "not_found") {
      return notFound("Eligible legacy subscription not found");
    }
    if (result.status === "owners_changed") {
      return badRequestMessage(
        "Organization members changed; refresh billing and try again",
      );
    }
    if (result.status === "conflict") {
      return conflict("Another subscription update is in progress");
    }
    return { status: 200 as const, body: result.preview };
  },
);

const usagePackMigrationConfirmAuthed$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const access = set(usagePackManagementAccess$, signal);
    if (!access.allowed) {
      return access.response;
    }
    const bodyResult = await get(
      bodyResultOf(billingUsagePackMigrationContract.confirm),
    );
    signal.throwIfAborted();
    if (!bodyResult.ok) {
      return bodyResult.response;
    }
    const { migrationId } = get(
      pathParamsOf(billingUsagePackMigrationContract.confirm),
    );
    const ownerIds = (
      await loadUsagePackMigrationOwners(
        get(clerk$),
        access.auth.orgId,
        access.auth.userId,
        signal,
      )
    ).map((owner) => {
      return "userId" in owner ? owner.userId : owner.invitationId;
    });
    const result = await set(
      confirmUsagePackSubscriptionMigration$,
      {
        orgId: access.auth.orgId,
        migrationId,
        ownerIds,
      },
      signal,
    );
    if (result.status === "not_found") {
      return notFound("Usage pack migration not found");
    }
    if (result.status === "paid_pack_required") {
      return badRequestMessage(PAID_USAGE_PACK_REQUIRED_MESSAGE);
    }
    if (result.status === "expired") {
      return badRequestMessage("Usage pack migration preview expired");
    }
    if (result.status === "owners_changed") {
      return conflict(
        "Organization members changed; create a new migration preview",
      );
    }
    if (result.status === "conflict") {
      return conflict("Usage pack migration is no longer available");
    }
    return { status: 200 as const, body: result.response };
  },
);

const usagePackMigrationRevisionPreviewAuthed$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const access = set(usagePackManagementAccess$, signal);
    if (!access.allowed) {
      return access.response;
    }
    const bodyResult = await get(
      bodyResultOf(billingUsagePackMigrationContract.previewRevision),
    );
    signal.throwIfAborted();
    if (!bodyResult.ok) {
      return bodyResult.response;
    }
    const { migrationId } = get(
      pathParamsOf(billingUsagePackMigrationContract.previewRevision),
    );
    const owners = await loadUsagePackMigrationOwners(
      get(clerk$),
      access.auth.orgId,
      access.auth.userId,
      signal,
    );
    const result = await set(
      previewUsagePackSubscriptionMigrationRevision$,
      {
        orgId: access.auth.orgId,
        migrationId,
        targetTier: bodyResult.data.targetTier,
        memberUsagePacks: bodyResult.data.memberUsagePacks,
        owners,
      },
      signal,
    );
    if (result.status === "not_found") {
      return notFound("Scheduled usage pack migration not found");
    }
    if (result.status === "owners_changed") {
      return badRequestMessage(
        "Organization members changed; refresh billing and try again",
      );
    }
    if (result.status === "same_configuration") {
      return badRequestMessage("The migration configuration is unchanged");
    }
    if (result.status === "conflict") {
      return conflict("Usage pack migration cannot be revised");
    }
    return { status: 200 as const, body: result.preview };
  },
);

const usagePackMigrationRevisionConfirmAuthed$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const access = set(usagePackManagementAccess$, signal);
    if (!access.allowed) {
      return access.response;
    }
    const bodyResult = await get(
      bodyResultOf(billingUsagePackMigrationContract.confirmRevision),
    );
    signal.throwIfAborted();
    if (!bodyResult.ok) {
      return bodyResult.response;
    }
    const { migrationId } = get(
      pathParamsOf(billingUsagePackMigrationContract.confirmRevision),
    );
    const owners = await loadUsagePackMigrationOwners(
      get(clerk$),
      access.auth.orgId,
      access.auth.userId,
      signal,
    );
    const result = await set(
      confirmUsagePackSubscriptionMigrationRevision$,
      {
        orgId: access.auth.orgId,
        migrationId,
        targetTier: bodyResult.data.targetTier,
        memberUsagePacks: bodyResult.data.memberUsagePacks,
        owners,
        previewToken: bodyResult.data.previewToken,
      },
      signal,
    );
    if (result.status === "not_found") {
      return notFound("Scheduled usage pack migration not found");
    }
    if (result.status === "invalid_preview") {
      return badRequestMessage(
        "Usage pack migration preview is invalid or expired",
      );
    }
    if (result.status === "owners_changed") {
      return conflict(
        "Organization members changed; create a new migration preview",
      );
    }
    if (result.status === "conflict") {
      return conflict("Usage pack migration configuration changed");
    }
    return { status: 200 as const, body: result.response };
  },
);

const usagePackManagementGet$ = stripeBillingRoute(
  usagePackManagementGetAuthed$,
);
const usagePackChangePreview$ = stripeBillingRoute(
  usagePackChangePreviewAuthed$,
);
const usagePackChangeConfirm$ = stripeBillingRoute(
  usagePackChangeConfirmAuthed$,
);

const usagePackSubscriptionChangePreviewAuthed$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const access = set(usagePackManagementAccess$, signal);
    if (!access.allowed) {
      return access.response;
    }
    const bodyResult = await get(
      bodyResultOf(
        billingUsagePackManagementContract.previewSubscriptionChange,
      ),
    );
    signal.throwIfAborted();
    if (!bodyResult.ok) {
      return bodyResult.response;
    }
    if (!hasPaidMemberUsagePack(bodyResult.data.memberUsagePacks)) {
      return badRequestMessage(PAID_USAGE_PACK_REQUIRED_MESSAGE);
    }
    const previewEnabled = bodyResult.data.supportsInAppPreview === true;
    if (
      !billingPreviewReturnUrlAllowed(previewEnabled, bodyResult.data.returnUrl)
    ) {
      return badRequestMessage(
        "returnUrl must match the platform origin for in-app billing",
      );
    }
    const management = await set(getUsagePackManagement$, access.auth.orgId);
    signal.throwIfAborted();
    if (!management) {
      return notFound("Usage pack subscription not found");
    }
    const memberValidation = await validateUsagePackSubscriptionMembers(
      {
        clerk: get(clerk$),
        orgId: access.auth.orgId,
        memberUsagePacks: bodyResult.data.memberUsagePacks,
        allocatedMemberIds: management.allocations.map((allocation) => {
          return allocation.memberId;
        }),
      },
      signal,
    );
    signal.throwIfAborted();
    if (memberValidation === "members_changed") {
      return badRequestMessage(
        "Organization members changed; refresh billing and try again",
      );
    }
    const promotionCodesEnabled = await set(
      subscriptionPromotionsEnabled$,
      previewEnabled,
    );
    signal.throwIfAborted();
    const promotionCode = bodyResult.data.promotionCode;
    if (invalidPromotion(promotionCode, promotionCodesEnabled)) {
      return badRequestMessage("Promotion codes are unavailable");
    }
    const result = await set(
      previewUsagePackSubscriptionChange$,
      {
        orgId: access.auth.orgId,
        promotionCodesEnabled,
        promotionCode,
        targetTier: bodyResult.data.targetTier,
        memberUsagePacks: bodyResult.data.memberUsagePacks,
      },
      signal,
    );
    if (result.status === "invalid_promotion") {
      return badRequestMessage("Promotion code does not apply to this change");
    }
    if (result.status === "not_found") {
      return notFound("Usage pack subscription not found");
    }
    if (result.status === "same_configuration") {
      return badRequestMessage("The subscription configuration is unchanged");
    }
    if (result.status === "invalid_members") {
      return badRequestMessage(
        "Organization members changed; refresh billing and try again",
      );
    }
    if (isUsagePackSubscriptionChangeConflict(result)) {
      return conflict(
        USAGE_PACK_SUBSCRIPTION_CHANGE_CONFLICT_MESSAGES[result.status],
      );
    }
    if (
      result.preview.immediateAmountCents > 0 &&
      previewEnabled &&
      bodyResult.data.returnUrl
    ) {
      const route = await set(
        routeUsagePackPaymentPreview$,
        {
          orgId: access.auth.orgId,
          operation: "usage_pack_subscription",
          operationId: result.preview.changeId,
          returnUrl: bodyResult.data.returnUrl,
          useWriteDb: true,
        },
        signal,
      );
      if (route.kind === "not_found") {
        return notFound("Usage pack subscription not found");
      }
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

const usagePackSubscriptionChangeConfirmAuthed$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const access = set(usagePackManagementAccess$, signal);
    if (!access.allowed) {
      return access.response;
    }
    const bodyResult = await get(
      bodyResultOf(
        billingUsagePackManagementContract.confirmSubscriptionChange,
      ),
    );
    signal.throwIfAborted();
    if (!bodyResult.ok) {
      return bodyResult.response;
    }
    let paymentMethod: BillingPurchasePaymentMethod | undefined;
    if (bodyResult.data.paymentMethodPreviewToken) {
      const revalidated = await set(
        revalidateUsagePackPaymentPreview$,
        {
          orgId: access.auth.orgId,
          operation: "usage_pack_subscription",
          operationId: bodyResult.data.changeId,
          token: bodyResult.data.paymentMethodPreviewToken,
          useWriteDb: true,
        },
        signal,
      );
      if (revalidated.kind === "invalid_preview") {
        return conflict("Usage pack subscription preview is no longer valid");
      }
      paymentMethod = revalidated.paymentMethod;
    }
    const result = await set(
      confirmUsagePackSubscriptionChange$,
      {
        orgId: access.auth.orgId,
        changeId: bodyResult.data.changeId,
        paymentMethod,
        promotionsEnabled: await set(subscriptionPromotionsEnabled$, true),
      },
      signal,
    );
    if (result.status === "not_found") {
      return notFound("Usage pack subscription not found");
    }
    if (result.status === "payment_failed") {
      return badRequestMessage(
        "Payment failed. Check your payment method and review the subscription change again.",
      );
    }
    if (result.status === "expired") {
      return badRequestMessage("Usage pack subscription preview expired");
    }
    if (isUsagePackSubscriptionChangeConflict(result)) {
      return conflict(
        USAGE_PACK_SUBSCRIPTION_CHANGE_CONFLICT_MESSAGES[result.status],
      );
    }
    return { status: 200 as const, body: result.response };
  },
);

const usagePackSubscriptionChangePreview$ = stripeBillingRoute(
  withBillingClerkRateLimit(usagePackSubscriptionChangePreviewAuthed$),
);
const usagePackMigrationGet$ = stripeBillingRoute(usagePackMigrationGetAuthed$);
const usagePackMigrationPreview$ = stripeBillingRoute(
  withBillingClerkRateLimit(usagePackMigrationPreviewAuthed$),
);
const usagePackMigrationConfirm$ = stripeBillingRoute(
  withBillingClerkRateLimit(usagePackMigrationConfirmAuthed$),
);
const usagePackMigrationRevisionPreview$ = stripeBillingRoute(
  withBillingClerkRateLimit(usagePackMigrationRevisionPreviewAuthed$),
);
const usagePackMigrationRevisionConfirm$ = stripeBillingRoute(
  withBillingClerkRateLimit(usagePackMigrationRevisionConfirmAuthed$),
);
const usagePackSubscriptionChangeConfirm$ = stripeBillingRoute(
  usagePackSubscriptionChangeConfirmAuthed$,
);

const checkoutCompleteAuthed$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    if (auth.orgRole !== "admin") {
      return adminRequired;
    }
    signal.throwIfAborted();

    const bodyResult = await get(
      bodyResultOf(billingCheckoutCompletionContract.complete),
    );
    signal.throwIfAborted();
    if (!bodyResult.ok) {
      return bodyResult.response;
    }

    const result = await set(
      completeCheckoutSession$,
      { orgId: auth.orgId, sessionId: bodyResult.data.sessionId },
      signal,
    );
    signal.throwIfAborted();

    if (result.status === "customer_mismatch") {
      return badRequestMessage(
        "Checkout session does not belong to current organization",
      );
    }
    if (result.status === "expired") {
      return badRequestMessage("Checkout session expired");
    }
    if (result.status === "tier_conflict") {
      return badRequestMessage(
        checkoutTierConflictMessage({
          currentTier: result.currentTier,
          targetTier: result.targetTier,
        }),
      );
    }

    if (result.status === "pending") {
      return { status: 200 as const, body: { completed: false } };
    }

    if (result.status === "paid_invoice_ready") {
      const reconciledOrgId = await set(
        reconcilePaidStripeInvoice$,
        result.paidInvoice,
        signal,
      );
      signal.throwIfAborted();
      if (reconciledOrgId !== auth.orgId) {
        throw new Error(
          `Paid Checkout invoice ${result.paidInvoice.id} did not reconcile to org ${auth.orgId}`,
        );
      }
    }

    return {
      status: 200 as const,
      body: {
        completed: true,
      },
    };
  },
);

const checkoutComplete$ = stripeBillingRoute(checkoutCompleteAuthed$);

export const billingCheckoutRoutes: readonly RouteEntry[] = [
  {
    route: billingCheckoutCompletionContract.complete,
    handler: checkoutComplete$,
  },
  {
    route: billingUsagePackCheckoutContract.create,
    handler: usagePackCheckout$,
  },
  {
    route: billingUsagePackCheckoutContract.confirm,
    handler: usagePackCheckoutConfirm$,
  },
  {
    route: billingUsagePackCatalogContract.get,
    handler: usagePackCatalog$,
  },
  {
    route: billingUsagePackManagementContract.get,
    handler: usagePackManagementGet$,
  },
  {
    route: billingUsagePackManagementContract.previewChange,
    handler: usagePackChangePreview$,
  },
  {
    route: billingUsagePackManagementContract.confirmChange,
    handler: usagePackChangeConfirm$,
  },
  {
    route: billingUsagePackManagementContract.previewSubscriptionChange,
    handler: usagePackSubscriptionChangePreview$,
  },
  {
    route: billingUsagePackManagementContract.confirmSubscriptionChange,
    handler: usagePackSubscriptionChangeConfirm$,
  },
  {
    route: billingUsagePackMigrationContract.get,
    handler: usagePackMigrationGet$,
  },
  {
    route: billingUsagePackMigrationContract.preview,
    handler: usagePackMigrationPreview$,
  },
  {
    route: billingUsagePackMigrationContract.confirm,
    handler: usagePackMigrationConfirm$,
  },
  {
    route: billingUsagePackMigrationContract.previewRevision,
    handler: usagePackMigrationRevisionPreview$,
  },
  {
    route: billingUsagePackMigrationContract.confirmRevision,
    handler: usagePackMigrationRevisionConfirm$,
  },
];
