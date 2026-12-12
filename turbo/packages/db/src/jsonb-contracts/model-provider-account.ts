import type { ModelProviderResponse } from "@okouai/api-contracts/contracts/model-providers";

export interface ModelProviderSubscriptionUsageCache {
  // A read in progress leaves the previous observation and its age intact.
  // Replacing or clearing the account snapshot invalidates that read.
  readonly pendingRead?: {
    readonly id: string;
    readonly startedAtMs: number;
    readonly expiresAtMs: number;
  };
  // Distinguish a completed read from the previous snapshot on a failed refresh.
  readonly lastRead?: {
    readonly id: string;
    readonly hasUsage: boolean;
  };
  // A reset-only observation can outlive the reading it cannot extend.
  // Keep it for the next measurement, separate from the older amount.
  readonly laterResets?: NonNullable<
    ModelProviderResponse["subscriptionUsage"]
  >;
  // A usable quota read may omit one previously exhausted window.
  readonly retainedExhaustion?: {
    readonly period: "fiveHour" | "weekly";
    readonly value: NonNullable<
      NonNullable<ModelProviderResponse["subscriptionUsage"]>["fiveHour"]
    >;
    readonly cachedAtMs: number;
  };
  // Only values observed with the quota share its timestamp. Keep an
  // independent reading out of fields that older readers date by the quota.
  readonly separateBalance?: {
    readonly value: NonNullable<ModelProviderResponse["subscriptionCredits"]>;
    readonly cachedAtMs: number;
  };
  readonly separateResetCount?: {
    readonly value: number;
    readonly cachedAtMs: number;
  };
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
