import type { ModelProviderResponse } from "@okouai/api-contracts/contracts/model-providers";

// Per-binding observations must never be copied into another member's response.
export interface SubscriptionCredentialState {
  readonly usageAuthRetryAfterMs?: number;
  readonly lastRefreshedAtMs?: number;
  readonly quotaObservedAtMs?: number;
  readonly profileObservedAtMs?: number;
  readonly creditObservedAtMs?: number;
  readonly accountEmail?: string | null;
  readonly codexWorkspaceConfirmed?: boolean;
}

export interface SharedSubscriptionUsage {
  // Time of the last Guest grant, including failed attempts.
  readonly lastUsageRequestAtMs?: number;
  // Capture time of the latest Codex credit summary.
  readonly metadataObservedAtMs?: number;
  readonly planType?: string | null;
  readonly workspaceName?: string | null;
  readonly profileObservedAtMs?: number;
  readonly usageRetryAfterMs?: number;
  readonly subscriptionUsage?: ModelProviderResponse["subscriptionUsage"];
  // Grok reports one allowance. Its period and reset use the shared columns.
  readonly grokUsedPercent?: number | null;
  readonly subscriptionCredits?: ModelProviderResponse["subscriptionCredits"];
  readonly subscriptionResetCredits?: number | null;
  readonly subscriptionResetCreditsNextExpiresAt?: string | null;
  // The two Codex responses arrive independently, in either order.
  readonly resetCreditExpiryObservedAtMs?: number;
  // Counts captured before a prior credit deadline cannot inherit a later expiry.
  readonly resetCreditCountValidFromMs?: number;
}
