import { isFeatureEnabled } from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { createUserFeatureSwitchContext } from "../services/feature-switches.service";
import { command } from "ccstate";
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

import { billingRedirectAllowed } from "../../lib/billing-redirect";
import {
  badRequestMessage,
  conflict,
  notFound,
  providerUnavailable,
} from "../../lib/error";
import { organizationAuthContext$ } from "../auth/auth-context";
import { pathParamsOf, queryOf } from "../context/request";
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
import {
  billingPreviewReturnUrlError,
  statusErrorResponse,
  stripeBillingAdminJsonRoute,
  stripeBillingAdminRoute,
} from "./billing-clerk-rate-limit";

const USAGE_PACK_PLAN_ENDING_MESSAGE =
  "Your Plan is scheduled to end before this usage pack change can take effect. Restore your Plan first, then try again.";
const MEMBERS_CHANGED_MESSAGE =
  "Organization members changed; refresh billing and try again";
const MIGRATION_MEMBERS_CHANGED_MESSAGE =
  "Organization members changed; create a new migration preview";
const USAGE_PACK_NOT_FOUND_MESSAGE = "Usage pack subscription not found";
const USAGE_PACK_CONFLICT_MESSAGE =
  "Another usage pack billing change is in progress";

function requireMembershipUserId(membership: UsagePackMembership): string {
  const userId = membership.publicUserData?.userId;
  if (!userId) {
    throw new Error("Clerk organization membership is missing its user ID");
  }
  return userId;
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
  const activeMemberIds = memberships.map(requireMembershipUserId);
  return memberUsagePackIdsMatch(args.memberUsagePacks, activeMemberIds)
    ? "valid"
    : "members_changed";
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
      return { userId: requireMembershipUserId(membership) };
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
  const memberIds = memberships.map(requireMembershipUserId);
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

const reconcilePaidInvoiceForOrg$ = command(
  async (
    { set },
    orgId: string,
    invoice: Parameters<(typeof reconcilePaidStripeInvoice$)["write"]>[1],
    label: string,
    signal: AbortSignal,
  ) => {
    const reconciledOrgId = await set(
      reconcilePaidStripeInvoice$,
      invoice,
      signal,
    );
    signal.throwIfAborted();
    if (reconciledOrgId !== orgId) {
      throw new Error(
        `Paid ${label} invoice ${invoice.id} did not reconcile to org ${orgId}`,
      );
    }
  },
);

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
      await set(
        reconcilePaidInvoiceForOrg$,
        orgId,
        result.paidInvoice,
        "usage pack purchase",
        signal,
      );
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

const rateLimitedBillingRoute = { rateLimitClerk: true } as const;

const usagePackCheckoutRoute = stripeBillingAdminJsonRoute(
  billingUsagePackCheckoutContract.create,
  command(async ({ get, set }, { auth, body }, signal) => {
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
      { clerk, orgId: auth.orgId, selections: body.memberUsagePacks },
      signal,
    );
    signal.throwIfAborted();
    if (!allocations) {
      return badRequestMessage(MEMBERS_CHANGED_MESSAGE);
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
    if (result.status !== "preview" && result.status !== "checkout") {
      return statusErrorResponse(result.status, {
        invalid_promotion: [400, "This promotion code cannot be applied"],
        conflict: [
          409,
          "Another usage pack purchase changed concurrently; refresh billing and try again",
        ],
      });
    }
    return {
      status: 200 as const,
      body: result.status === "preview" ? result.preview : { url: result.url },
    };
  }),
  rateLimitedBillingRoute,
);

const usagePackCatalogAuthed$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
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

const usagePackPaymentPreviewToken$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly operation: "usage_pack_allocation" | "usage_pack_subscription";
      readonly operationId: string;
      readonly immediateAmountCents: number;
      readonly previewEnabled: boolean;
      readonly returnUrl: string | undefined;
    },
    signal: AbortSignal,
  ): Promise<
    | { readonly kind: "not_found" }
    | {
        readonly kind: "ok";
        readonly paymentMethodPreviewToken: string | undefined;
      }
  > => {
    if (
      args.immediateAmountCents > 0 &&
      args.previewEnabled &&
      args.returnUrl
    ) {
      const route = await set(
        routeUsagePackPaymentPreview$,
        {
          orgId: args.orgId,
          operation: args.operation,
          operationId: args.operationId,
          returnUrl: args.returnUrl,
          useWriteDb: true,
        },
        signal,
      );
      if (route.kind === "not_found") {
        return { kind: "not_found" };
      }
      return {
        kind: "ok",
        paymentMethodPreviewToken: route.paymentMethodPreviewToken,
      };
    }
    return { kind: "ok", paymentMethodPreviewToken: undefined };
  },
);

const usagePackRevalidatedPaymentMethod$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly operation: "usage_pack_allocation" | "usage_pack_subscription";
      readonly operationId: string;
      readonly token: string | undefined;
      readonly invalidMessage: string;
    },
    signal: AbortSignal,
  ): Promise<
    | {
        readonly ok: true;
        readonly paymentMethod: BillingPurchasePaymentMethod | undefined;
      }
    | { readonly ok: false; readonly response: ReturnType<typeof conflict> }
  > => {
    if (!args.token) {
      return { ok: true, paymentMethod: undefined };
    }
    const revalidated = await set(
      revalidateUsagePackPaymentPreview$,
      {
        orgId: args.orgId,
        operation: args.operation,
        operationId: args.operationId,
        token: args.token,
        useWriteDb: true,
      },
      signal,
    );
    if (revalidated.kind === "invalid_preview") {
      return { ok: false, response: conflict(args.invalidMessage) };
    }
    return { ok: true, paymentMethod: revalidated.paymentMethod };
  },
);

const usagePackManagementGetAuthed$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    const management = await set(
      usagePackManagement$,
      auth.orgId,
      get(queryOf(billingUsagePackManagementContract.get)).pricing ===
        "renewal" && (await set(subscriptionPromotionsEnabled$, true)),
      signal,
    );
    signal.throwIfAborted();
    if (management === "pricing_unavailable") {
      return providerUnavailable("Stripe renewal preview unavailable");
    }
    if (!management) {
      return notFound(USAGE_PACK_NOT_FOUND_MESSAGE);
    }
    return { status: 200 as const, body: management };
  },
);

const usagePackMigrationGetAuthed$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    const result = await set(getUsagePackMigrationState$, auth.orgId, signal);
    signal.throwIfAborted();
    if (result.status !== "ready") {
      return statusErrorResponse(result.status, {
        not_found: [404, "Legacy subscription migration is not available"],
        conflict: [409, "Another subscription update is in progress"],
      });
    }
    return { status: 200 as const, body: result.state };
  },
);

export const billingCheckoutRoutes: readonly RouteEntry[] = [
  stripeBillingAdminJsonRoute(
    billingCheckoutCompletionContract.complete,
    command(async ({ set }, { auth, body }, signal) => {
      const result = await set(
        completeCheckoutSession$,
        { orgId: auth.orgId, sessionId: body.sessionId },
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
        await set(
          reconcilePaidInvoiceForOrg$,
          auth.orgId,
          result.paidInvoice,
          "Checkout",
          signal,
        );
      }
      return { status: 200 as const, body: { completed: true } };
    }),
  ),
  usagePackCheckoutRoute,
  stripeBillingAdminJsonRoute(
    billingUsagePackCheckoutContract.confirm,
    command(async ({ set }, { auth, body }, signal) => {
      return await set(
        confirmUsagePackPurchaseForOrg$,
        auth.orgId,
        auth.userId,
        body.previewToken,
        signal,
      );
    }),
  ),
  {
    route: billingUsagePackCatalogContract.get,
    handler: stripeBillingAdminRoute(usagePackCatalogAuthed$),
  },
  {
    route: billingUsagePackManagementContract.get,
    handler: stripeBillingAdminRoute(usagePackManagementGetAuthed$),
  },
  stripeBillingAdminJsonRoute(
    billingUsagePackManagementContract.previewChange,
    command(async ({ set }, { auth, body }, signal) => {
      const previewEnabled = body.supportsInAppPreview === true;
      const returnUrlError = billingPreviewReturnUrlError(
        previewEnabled,
        body.returnUrl,
      );
      if (returnUrlError) {
        return returnUrlError;
      }
      const result = await set(
        previewUsagePackAllocationChange$,
        {
          orgId: auth.orgId,
          userId: body.memberId,
          targetUsagePackUsd: body.targetUsagePackUsd,
        },
        signal,
      );
      if (result.status !== "ready") {
        return statusErrorResponse(result.status, {
          not_found: [404, "Usage pack allocation not found"],
          same_package: [400, "Member already has this usage pack"],
          plan_ending: [409, USAGE_PACK_PLAN_ENDING_MESSAGE],
          conflict: [409, USAGE_PACK_CONFLICT_MESSAGE],
        });
      }
      const previewToken = await set(
        usagePackPaymentPreviewToken$,
        {
          orgId: auth.orgId,
          operation: "usage_pack_allocation",
          operationId: result.preview.changeId,
          immediateAmountCents: result.preview.immediateAmountCents,
          previewEnabled,
          returnUrl: body.returnUrl,
        },
        signal,
      );
      if (previewToken.kind === "not_found") {
        return notFound(USAGE_PACK_NOT_FOUND_MESSAGE);
      }
      return {
        status: 200 as const,
        body: {
          ...result.preview,
          ...(previewToken.paymentMethodPreviewToken
            ? {
                paymentMethodPreviewToken:
                  previewToken.paymentMethodPreviewToken,
              }
            : {}),
        },
      };
    }),
  ),
  stripeBillingAdminJsonRoute(
    billingUsagePackManagementContract.confirmChange,
    command(async ({ get, set }, { auth, body }, signal) => {
      const { changeId } = get(
        pathParamsOf(billingUsagePackManagementContract.confirmChange),
      );
      const revalidated = await set(
        usagePackRevalidatedPaymentMethod$,
        {
          orgId: auth.orgId,
          operation: "usage_pack_allocation",
          operationId: changeId,
          token: body.paymentMethodPreviewToken,
          invalidMessage: "Usage pack change preview is no longer valid",
        },
        signal,
      );
      if (!revalidated.ok) {
        return revalidated.response;
      }
      await set(
        repairUsagePackConfigurationBeforeConfirmation$,
        { orgId: auth.orgId, changeId },
        signal,
      );
      const prepared = await set(
        prepareUsagePackChangeConfirmation$,
        { orgId: auth.orgId, changeId },
        signal,
      );
      const result = await set(
        confirmUsagePackAllocationChange$,
        {
          orgId: auth.orgId,
          changeId,
          paymentMethod: revalidated.paymentMethod,
          prepared,
        },
        signal,
      );
      if (result.status !== "confirmed") {
        return statusErrorResponse(result.status, {
          not_found: [404, "Usage pack change not found"],
          expired: [400, "Usage pack change preview expired"],
          plan_ending: [409, USAGE_PACK_PLAN_ENDING_MESSAGE],
          conflict: [
            409,
            "Usage pack allocation changed; create a new preview",
          ],
        });
      }
      return { status: 200 as const, body: result.response };
    }),
  ),
  stripeBillingAdminJsonRoute(
    billingUsagePackManagementContract.previewSubscriptionChange,
    command(async ({ get, set }, { auth, body }, signal) => {
      if (!hasPaidMemberUsagePack(body.memberUsagePacks)) {
        return badRequestMessage(PAID_USAGE_PACK_REQUIRED_MESSAGE);
      }
      const previewEnabled = body.supportsInAppPreview === true;
      const returnUrlError = billingPreviewReturnUrlError(
        previewEnabled,
        body.returnUrl,
      );
      if (returnUrlError) {
        return returnUrlError;
      }
      const management = await set(getUsagePackManagement$, auth.orgId);
      signal.throwIfAborted();
      if (!management) {
        return notFound(USAGE_PACK_NOT_FOUND_MESSAGE);
      }
      const memberValidation = await validateUsagePackSubscriptionMembers(
        {
          clerk: get(clerk$),
          orgId: auth.orgId,
          memberUsagePacks: body.memberUsagePacks,
          allocatedMemberIds: management.allocations.map((allocation) => {
            return allocation.memberId;
          }),
        },
        signal,
      );
      signal.throwIfAborted();
      if (memberValidation === "members_changed") {
        return badRequestMessage(MEMBERS_CHANGED_MESSAGE);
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
        previewUsagePackSubscriptionChange$,
        {
          orgId: auth.orgId,
          promotionCodesEnabled,
          promotionCode: body.promotionCode,
          targetTier: body.targetTier,
          memberUsagePacks: body.memberUsagePacks,
        },
        signal,
      );
      if (result.status !== "ready") {
        return statusErrorResponse(result.status, {
          invalid_promotion: [
            400,
            "Promotion code does not apply to this change",
          ],
          not_found: [404, USAGE_PACK_NOT_FOUND_MESSAGE],
          same_configuration: [
            400,
            "The subscription configuration is unchanged",
          ],
          invalid_members: [400, MEMBERS_CHANGED_MESSAGE],
          plan_ending: [409, USAGE_PACK_PLAN_ENDING_MESSAGE],
          conflict: [409, USAGE_PACK_CONFLICT_MESSAGE],
        });
      }
      const previewToken = await set(
        usagePackPaymentPreviewToken$,
        {
          orgId: auth.orgId,
          operation: "usage_pack_subscription",
          operationId: result.preview.changeId,
          immediateAmountCents: result.preview.immediateAmountCents,
          previewEnabled,
          returnUrl: body.returnUrl,
        },
        signal,
      );
      if (previewToken.kind === "not_found") {
        return notFound(USAGE_PACK_NOT_FOUND_MESSAGE);
      }
      return {
        status: 200 as const,
        body: {
          ...result.preview,
          ...(previewToken.paymentMethodPreviewToken
            ? {
                paymentMethodPreviewToken:
                  previewToken.paymentMethodPreviewToken,
              }
            : {}),
        },
      };
    }),
    rateLimitedBillingRoute,
  ),
  stripeBillingAdminJsonRoute(
    billingUsagePackManagementContract.confirmSubscriptionChange,
    command(async ({ set }, { auth, body }, signal) => {
      const revalidated = await set(
        usagePackRevalidatedPaymentMethod$,
        {
          orgId: auth.orgId,
          operation: "usage_pack_subscription",
          operationId: body.changeId,
          token: body.paymentMethodPreviewToken,
          invalidMessage: "Usage pack subscription preview is no longer valid",
        },
        signal,
      );
      if (!revalidated.ok) {
        return revalidated.response;
      }
      const result = await set(
        confirmUsagePackSubscriptionChange$,
        {
          orgId: auth.orgId,
          changeId: body.changeId,
          paymentMethod: revalidated.paymentMethod,
          promotionsEnabled: await set(subscriptionPromotionsEnabled$, true),
        },
        signal,
      );
      if (result.status !== "confirmed") {
        return statusErrorResponse(result.status, {
          not_found: [404, USAGE_PACK_NOT_FOUND_MESSAGE],
          payment_failed: [
            400,
            "Payment failed. Check your payment method and review the subscription change again.",
          ],
          expired: [400, "Usage pack subscription preview expired"],
          plan_ending: [409, USAGE_PACK_PLAN_ENDING_MESSAGE],
          conflict: [409, USAGE_PACK_CONFLICT_MESSAGE],
        });
      }
      return { status: 200 as const, body: result.response };
    }),
  ),
  {
    route: billingUsagePackMigrationContract.get,
    handler: stripeBillingAdminRoute(usagePackMigrationGetAuthed$),
  },
  stripeBillingAdminJsonRoute(
    billingUsagePackMigrationContract.preview,
    command(async ({ get, set }, { auth, body }, signal) => {
      const owners = await loadUsagePackMigrationOwners(
        get(clerk$),
        auth.orgId,
        auth.userId,
        signal,
      );
      const result = await set(
        previewUsagePackSubscriptionMigration$,
        {
          orgId: auth.orgId,
          targetTier: body.targetTier,
          memberUsagePacks: body.memberUsagePacks,
          owners,
        },
        signal,
      );
      if (result.status !== "ready") {
        return statusErrorResponse(result.status, {
          not_found: [404, "Eligible legacy subscription not found"],
          owners_changed: [400, MEMBERS_CHANGED_MESSAGE],
          conflict: [409, "Another subscription update is in progress"],
        });
      }
      return { status: 200 as const, body: result.preview };
    }),
    rateLimitedBillingRoute,
  ),
  stripeBillingAdminJsonRoute(
    billingUsagePackMigrationContract.confirm,
    command(async ({ get, set }, { auth }, signal) => {
      const { migrationId } = get(
        pathParamsOf(billingUsagePackMigrationContract.confirm),
      );
      const ownerIds = (
        await loadUsagePackMigrationOwners(
          get(clerk$),
          auth.orgId,
          auth.userId,
          signal,
        )
      ).map((owner) => {
        return "userId" in owner ? owner.userId : owner.invitationId;
      });
      const result = await set(
        confirmUsagePackSubscriptionMigration$,
        { orgId: auth.orgId, migrationId, ownerIds },
        signal,
      );
      if (result.status !== "confirmed") {
        return statusErrorResponse(result.status, {
          not_found: [404, "Usage pack migration not found"],
          paid_pack_required: [400, PAID_USAGE_PACK_REQUIRED_MESSAGE],
          expired: [400, "Usage pack migration preview expired"],
          owners_changed: [409, MIGRATION_MEMBERS_CHANGED_MESSAGE],
          conflict: [409, "Usage pack migration is no longer available"],
        });
      }
      return { status: 200 as const, body: result.response };
    }),
    rateLimitedBillingRoute,
  ),
  stripeBillingAdminJsonRoute(
    billingUsagePackMigrationContract.previewRevision,
    command(async ({ get, set }, { auth, body }, signal) => {
      const { migrationId } = get(
        pathParamsOf(billingUsagePackMigrationContract.previewRevision),
      );
      const owners = await loadUsagePackMigrationOwners(
        get(clerk$),
        auth.orgId,
        auth.userId,
        signal,
      );
      const result = await set(
        previewUsagePackSubscriptionMigrationRevision$,
        {
          orgId: auth.orgId,
          migrationId,
          targetTier: body.targetTier,
          memberUsagePacks: body.memberUsagePacks,
          owners,
        },
        signal,
      );
      if (result.status !== "ready") {
        return statusErrorResponse(result.status, {
          not_found: [404, "Scheduled usage pack migration not found"],
          owners_changed: [400, MEMBERS_CHANGED_MESSAGE],
          same_configuration: [400, "The migration configuration is unchanged"],
          conflict: [409, "Usage pack migration cannot be revised"],
        });
      }
      return { status: 200 as const, body: result.preview };
    }),
    rateLimitedBillingRoute,
  ),
  stripeBillingAdminJsonRoute(
    billingUsagePackMigrationContract.confirmRevision,
    command(async ({ get, set }, { auth, body }, signal) => {
      const { migrationId } = get(
        pathParamsOf(billingUsagePackMigrationContract.confirmRevision),
      );
      const owners = await loadUsagePackMigrationOwners(
        get(clerk$),
        auth.orgId,
        auth.userId,
        signal,
      );
      const result = await set(
        confirmUsagePackSubscriptionMigrationRevision$,
        {
          orgId: auth.orgId,
          migrationId,
          targetTier: body.targetTier,
          memberUsagePacks: body.memberUsagePacks,
          owners,
          previewToken: body.previewToken,
        },
        signal,
      );
      if (result.status !== "confirmed") {
        return statusErrorResponse(result.status, {
          not_found: [404, "Scheduled usage pack migration not found"],
          invalid_preview: [
            400,
            "Usage pack migration preview is invalid or expired",
          ],
          owners_changed: [409, MIGRATION_MEMBERS_CHANGED_MESSAGE],
          conflict: [409, "Usage pack migration configuration changed"],
        });
      }
      return { status: 200 as const, body: result.response };
    }),
    rateLimitedBillingRoute,
  ),
];
