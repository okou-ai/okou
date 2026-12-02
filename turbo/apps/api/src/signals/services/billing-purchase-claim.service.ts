import { BILLING_PURCHASE_PREVIEW_TTL_MS } from "./billing-purchase-preview-token.service";

/**
 * Existing "subscription payment not complete" status reused as the claim
 * marker of an initial purchase whose Stripe subscription is being created.
 *
 * - Usage pack: `usage_pack_subscriptions.subscription_status` of the claimed
 *   snapshot while `stripe_subscription_id` and the Checkout Session are NULL.
 */
export const USAGE_PACK_PURCHASE_CLAIM_STATUS = "incomplete";

/**
 * A claim older than twice the preview lifetime cannot belong to a running
 * confirmation. Recovery reads Stripe by the claimed purchase identity before
 * it retires or replaces such a claim.
 */
export const LEGACY_PLAN_PURCHASE_CLAIM_STALE_MS =
  2 * BILLING_PURCHASE_PREVIEW_TTL_MS;
export const USAGE_PACK_PURCHASE_CLAIM_STALE_MS =
  2 * BILLING_PURCHASE_PREVIEW_TTL_MS;
