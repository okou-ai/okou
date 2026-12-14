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
  // Timestamp of the last non-quota metadata observation (such as a
  // credits-only Codex response) when subscriptionUsageCachedAt did not move.
  readonly metadataObservedAtMs?: number;
  readonly antigravityQuotaRetryAfterMs?: number;
  // Automatic usage-read backoff deadline after Codex /wham/usage returns 401.
  readonly codexAuthRetryAfterMs?: number;
  // Marks an account whose Codex access token returned 401 before the cron
  // expiry horizon so the hourly refresh cron reconciles its shared grant group.
  readonly codexRefreshRequestedAtMs?: number;
  // Loop-guard deadline after an early-refresh-only Codex rotation; suppresses
  // further early refresh requests if the rotated token still returns 401.
  readonly codexEarlyRefreshRetryAfterMs?: number;
  readonly accountEmail?: string | null;
  readonly workspaceName?: string | null;
  readonly planType?: string | null;
  readonly subscriptionResetPeriod?: string | null;
  readonly subscriptionNextResetAt?: string | null;
  readonly subscriptionUsage?: ModelProviderResponse["subscriptionUsage"];
  readonly subscriptionCredits?: ModelProviderResponse["subscriptionCredits"];
  readonly subscriptionResetCredits?: number | null;
  readonly subscriptionResetCreditsNextExpiresAt?: string | null;
}
