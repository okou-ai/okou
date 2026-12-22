import type { ModelProviderResponse } from "@okouai/api-contracts/contracts/model-providers";

export interface ModelProviderSubscriptionUsageCache {
  // Short-lived claim coordinating overlapping refreshes for one account.
  // Replacing or clearing the snapshot revokes the claim.
  readonly pendingRead?: {
    readonly id: string;
    readonly startedAtMs: number;
    readonly expiresAtMs: number;
  };
  // Last completed refresh attempt ID, so waiting callers stop polling when
  // an attempt finishes without advancing subscriptionUsageCachedAt.
  readonly lastAttemptId?: string;
  // Shared by automatic API and Guest reads, including failed attempts.
  // Unlike pendingRead this does not block the host's quota reports.
  readonly lastUsageRequestAtMs?: number;
  // Timestamp of the last non-quota metadata observation (such as a
  // credits-only Codex response) when subscriptionUsageCachedAt did not move.
  readonly metadataObservedAtMs?: number;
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
  // How long the expiry above may be reused, and the deadline before which the
  // provider must not be asked for it again (epoch ms).
  readonly resetCreditExpiryTrustedUntilMs?: number;
  readonly resetCreditExpiryRetryAfterMs?: number;
}
