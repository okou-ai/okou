import type { ModelProviderResponse } from "@okouai/api-contracts/contracts/model-providers";

export interface ModelProviderSubscriptionUsageCache {
  // A read in progress leaves the previous observation and its age intact.
  // Replacing or clearing the account snapshot invalidates that read.
  readonly pendingRead?: {
    readonly id: string;
    readonly startedAtMs: number;
    readonly expiresAtMs: number;
  };
  // A completed read can change quota without advancing the snapshot's age.
  readonly lastRead?: {
    readonly id: string;
    readonly hasUsage: boolean;
  };
  // Credits can arrive without a usable quota snapshot.
  readonly creditsCachedAtMs?: number;
  // The optional expiry lookup can predate a forced quota refresh.
  readonly resetCreditExpiryTrustedUntilMs?: number;
  readonly antigravityQuotaRetryAfterMs?: number;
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
