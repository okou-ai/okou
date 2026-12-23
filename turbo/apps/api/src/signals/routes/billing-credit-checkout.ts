import { command, computed } from "ccstate";
import { billingCreditCheckoutContract } from "@okouai/api-contracts/contracts/billing";
import { orgPlanEntitlements } from "@okouai/db/runtime/org-plan-entitlement";
import { orgMetadataCanonicalWrites } from "@okouai/db/operations/org-metadata-canonical-write";
import { orgMetadata } from "@okouai/db/schema/org-metadata";
import { eq } from "drizzle-orm";

import { billingRedirectAllowed } from "../../lib/billing-redirect";
import { badRequestMessage } from "../../lib/error";
import { organizationAuthContext$ } from "../auth/auth-context";
import { db$, writeDb$ } from "../external/db";
import {
  activeCustomCreditUnitPriceId,
  confirmExistingBillingCreditPurchase$,
  createCreditCheckoutSession$,
  previewExistingBillingCreditPurchase$,
} from "../services/billing-checkout.service";
import { updateAutoRechargeConfig$ } from "../services/billing.service";
import {
  ORG_PLAN_CAPABILITY_SELECTION,
  orgPlanCapabilitiesFromRow,
} from "../services/org-plan-entitlement-read.service";
import { bootstrapOrgMetadataWithDefaultEntitlementSql } from "../services/org-plan-entitlements.service";
import type { RouteEntry } from "../route-entry";
import {
  statusErrorResponse,
  stripeBillingAdminJsonRoute,
} from "./billing-clerk-rate-limit";

const creditPurchaseCapabilities$ = computed(async (get) => {
  const { orgId } = get(organizationAuthContext$);
  const db = get(db$);
  // Read Plan and metadata in one snapshot: separate reads can mistake a
  // concurrent atomic bootstrap for metadata without a Plan. Either table
  // contributes the identity so an existing Plan never requires metadata.
  const identity = db.$with("credit_purchase_identity").as(
    db
      .select({ orgId: orgMetadata.orgId })
      .from(orgMetadata)
      .where(eq(orgMetadata.orgId, orgId))
      .union(
        db
          .select({ orgId: orgPlanEntitlements.orgId })
          .from(orgPlanEntitlements)
          .where(eq(orgPlanEntitlements.orgId, orgId)),
      ),
  );
  const [row] = await db
    .with(identity)
    .select({ plan: ORG_PLAN_CAPABILITY_SELECTION })
    .from(identity)
    .leftJoin(
      orgPlanEntitlements,
      eq(orgPlanEntitlements.orgId, identity.orgId),
    );
  if (!row) {
    return null;
  }
  if (row.plan) {
    return orgPlanCapabilitiesFromRow(row.plan, orgId);
  }
  throw new Error(`Missing org plan entitlement for ${orgId}`);
});

const bootstrapCreditAutoRechargeOrg$ = command(
  async ({ set }, orgId: string, signal: AbortSignal): Promise<void> => {
    const db = set(writeDb$);
    const metadata = db
      .insert(orgMetadataCanonicalWrites)
      .values({ orgId })
      .onConflictDoNothing({ target: orgMetadataCanonicalWrites.orgId })
      .returning({ orgId: orgMetadata.orgId, tier: orgMetadata.tier })
      .getSQL();
    // Only newly inserted metadata publishes a Plan; neither conflict repairs
    // or replaces an existing Plan. Publication is one atomic statement.
    await db.execute(
      bootstrapOrgMetadataWithDefaultEntitlementSql({ orgId, metadata }),
    );
    signal.throwIfAborted();
  },
);

const creditRouteOptions = {
  agentAccess: true,
  adminMessage: "Only org admins can buy credits",
} as const;

export const billingCreditCheckoutRoutes: readonly RouteEntry[] = [
  stripeBillingAdminJsonRoute(
    billingCreditCheckoutContract.create,
    command(async ({ get, set }, { auth, body }, signal) => {
      const {
        credits,
        successUrl,
        cancelUrl,
        autoRecharge,
        previewExistingBilling,
        supportsInAppPreview,
        promotionCode,
      } = body;

      const capabilities = await get(creditPurchaseCapabilities$);
      signal.throwIfAborted();
      if (capabilities?.canBuyCredits === false) {
        return badRequestMessage(
          "Credit purchases are not available for this workspace",
        );
      }
      if (
        !billingRedirectAllowed(successUrl) ||
        !billingRedirectAllowed(cancelUrl)
      ) {
        return badRequestMessage(
          "successUrl and cancelUrl must match the platform origin",
        );
      }
      if (!activeCustomCreditUnitPriceId()) {
        return badRequestMessage("Custom credit price not configured");
      }

      const allowPromotionCodes =
        supportsInAppPreview === true && !autoRecharge;
      if (promotionCode && !allowPromotionCodes) {
        return badRequestMessage("Promotion codes are unavailable");
      }

      if (autoRecharge?.enabled === true) {
        const threshold = autoRecharge.threshold;
        const amount = autoRecharge.amount;
        if (threshold === undefined || amount === undefined) {
          return badRequestMessage(
            "auto-recharge requires both threshold and amount",
          );
        }
        await set(bootstrapCreditAutoRechargeOrg$, auth.orgId, signal);
        signal.throwIfAborted();
        const updateResult = await set(
          updateAutoRechargeConfig$,
          { orgId: auth.orgId, enabled: true, threshold, amount },
          signal,
        );
        signal.throwIfAborted();
        if (!updateResult.ok) {
          return badRequestMessage(updateResult.error);
        }
      }

      // This shared route also serves the commit-addressed CLI, which requires
      // hosted Checkout, so in-app preview remains an explicit client opt-in.
      if (supportsInAppPreview === true || previewExistingBilling === true) {
        const preview = await set(
          previewExistingBillingCreditPurchase$,
          {
            orgId: auth.orgId,
            credits,
            successUrl,
            cancelUrl,
            promotionCode,
            allowPromotionCodes,
          },
          signal,
        );
        if (preview) {
          return { status: 200 as const, body: preview };
        }
        if (promotionCode) {
          return badRequestMessage(
            "Promotion code does not apply to this credit purchase",
          );
        }
      }

      const url = await set(
        createCreditCheckoutSession$,
        { orgId: auth.orgId, credits, successUrl, cancelUrl },
        signal,
      );
      signal.throwIfAborted();

      if (autoRecharge?.enabled === false) {
        const db = set(writeDb$);
        await db
          .update(orgMetadata)
          .set({
            autoRechargeEnabled: false,
            autoRechargeThreshold: null,
            autoRechargeAmount: null,
            autoRechargePendingAt: null,
          })
          .where(eq(orgMetadata.orgId, auth.orgId));
        signal.throwIfAborted();
      }

      return { status: 200 as const, body: { url } };
    }),
    creditRouteOptions,
  ),
  stripeBillingAdminJsonRoute(
    billingCreditCheckoutContract.confirm,
    command(async ({ get, set }, { auth, body }, signal) => {
      const capabilities = await get(creditPurchaseCapabilities$);
      signal.throwIfAborted();
      if (capabilities?.canBuyCredits === false) {
        return badRequestMessage(
          "Credit purchases are not available for this workspace",
        );
      }
      if (!activeCustomCreditUnitPriceId()) {
        return badRequestMessage("Custom credit price not configured");
      }

      const result = await set(
        confirmExistingBillingCreditPurchase$,
        auth.orgId,
        body.previewToken,
        signal,
      );
      if (result.status !== "confirmed") {
        return statusErrorResponse(result.status, {
          invalid_preview: [
            400,
            "Credit purchase preview expired or is no longer valid",
          ],
          billing_unavailable: [409, "Saved billing is no longer available"],
        });
      }
      return { status: 200 as const, body: result.response };
    }),
    creditRouteOptions,
  ),
];
