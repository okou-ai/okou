import type { ModelProviderResponse } from "@okouai/api-contracts/contracts/model-providers";

export interface ModelProviderSubscriptionUsageCache {
  // Time of the last Guest grant, including failed attempts.
  readonly lastUsageRequestAtMs?: number;
  // Timestamp of the last non-quota metadata observation (such as a
  // credits-only Codex response) when subscriptionUsageCachedAt did not move.
  readonly metadataObservedAtMs?: number;
  // A Codex profile can be newer than both the quota and the credit count.
  readonly profileObservedAtMs?: number;
  // Generic automatic usage-read backoff deadline (epoch ms). Reuse this key
  // across providers and backoff states instead of adding provider-specific
  // retry fields.
  readonly usageRetryAfterMs?: number;
  // Suppress repeat 401/403 reports only after an authorization rejection
  // during this cooldown. A 429 alone does not establish that.
  readonly usageAuthRejected?: boolean;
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
  // Retain a past deadline until a summary at or after it replaces the count.
  readonly resetCreditCountValidFromMs?: number;
}
