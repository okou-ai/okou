import type { ModelProviderResponse } from "@okouai/api-contracts/contracts/model-providers";

/** Account-scoped model permissions, independent of remaining usage. */
export interface ModelProviderSubscriptionModelAccess {
  readonly allowedModels?: readonly string[];
  readonly deniedModels?: readonly string[];
  readonly serviceTiers?: Readonly<Record<string, readonly string[]>>;
}

export interface ModelProviderSubscriptionUsageCache {
  readonly antigravityQuotaRetryAfterMs?: number;
  readonly accountEmail?: string | null;
  readonly workspaceName?: string | null;
  readonly planType?: string | null;
  readonly modelAccess?: ModelProviderSubscriptionModelAccess;
  readonly subscriptionResetPeriod?: string | null;
  readonly subscriptionNextResetAt?: string | null;
  readonly subscriptionUsage?: ModelProviderResponse["subscriptionUsage"];
  readonly subscriptionCredits?: ModelProviderResponse["subscriptionCredits"];
  readonly subscriptionResetCredits?: number | null;
  readonly subscriptionResetCreditsNextExpiresAt?: string | null;
}
