import type { ModelProviderResponse } from "@okouai/api-contracts/contracts/model-providers";

// Per-binding observations must never be copied into another member's response.
export interface SubscriptionCredentialState {
  readonly usageAuthRetryAfterMs?: number;
  readonly quotaObservedAtMs?: number;
  readonly profileObservedAtMs?: number;
  readonly creditObservedAtMs?: number;
  readonly workspaceName?: string | null;
  readonly accountEmail?: string | null;
  readonly codexWorkspaceConfirmed?: boolean;
}

export interface SharedSubscriptionUsage {
  // Time of the last Guest grant, including failed attempts.
  readonly lastUsageRequestAtMs?: number;
  // Capture time of the latest Codex credit summary.
  readonly metadataObservedAtMs?: number;
  readonly usageRetryAfterMs?: number;
  readonly subscriptionUsage?: ModelProviderResponse["subscriptionUsage"];
  readonly subscriptionCredits?: ModelProviderResponse["subscriptionCredits"];
  readonly subscriptionResetCredits?: number | null;
  readonly subscriptionResetCreditsNextExpiresAt?: string | null;
  // The two Codex responses arrive independently, in either order.
  readonly resetCreditExpiryObservedAtMs?: number;
  // Counts captured before a prior credit deadline cannot inherit a later expiry.
  readonly resetCreditCountValidFromMs?: number;
}

export interface ModelProviderSubscriptionUsageCache
  extends SharedSubscriptionUsage, SubscriptionCredentialState {
  readonly planType?: string | null;
  readonly subscriptionResetPeriod?: string | null;
  readonly subscriptionNextResetAt?: string | null;
}
