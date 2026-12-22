import type { ModelProviderResponse } from "@okouai/api-contracts/contracts/model-providers";

export interface ModelProviderSubscriptionUsageCache {
  // Time of the last Guest grant, including failed attempts.
  readonly lastUsageRequestAtMs?: number;
  // Capture time of the latest Codex credit summary or Google AI plan.
  readonly metadataObservedAtMs?: number;
  // A Codex profile can be newer than both the quota and the credit count.
  readonly profileObservedAtMs?: number;
  // Account rate limit and credential rejection expire independently. Token
  // rotation can resolve a 401 without lifting a concurrent Retry-After.
  readonly usageRetryAfterMs?: number;
  readonly usageAuthRetryAfterMs?: number;
  readonly accountEmail?: string | null;
  readonly workspaceName?: string | null;
  readonly planType?: string | null;
  readonly subscriptionResetPeriod?: string | null;
  readonly subscriptionNextResetAt?: string | null;
  readonly subscriptionUsage?: ModelProviderResponse["subscriptionUsage"];
  readonly subscriptionCredits?: ModelProviderResponse["subscriptionCredits"];
  readonly subscriptionResetCredits?: number | null;
  readonly subscriptionResetCreditsNextExpiresAt?: string | null;
  // The two Codex responses arrive independently, in either order.
  readonly resetCreditExpiryObservedAtMs?: number;
  // Counts captured before a prior credit deadline cannot inherit a later expiry.
  readonly resetCreditCountValidFromMs?: number;
}
