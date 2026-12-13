import type { ModelProviderResponse } from "@okouai/api-contracts/contracts/model-providers";

type Usage = NonNullable<ModelProviderResponse["subscriptionUsage"]>;

interface CachedWindow extends NonNullable<Usage["fiveHour"]> {
  // A duration or reset can arrive without a percentage, independently
  // of the account's last quota measurement.
  readonly reportedAtMs?: number;
  // A slower worker measured the amount after seeing a later report.
  // Keep that lower bound for reset ordering without moving the TTL.
  readonly measuredAfterMs?: number;
  // The window owns its duration and most recently reported reset. An
  // earlier amount may have a shorter lifetime or a different timestamp.
  // Leave the shared percentages null in that case for older readers.
  readonly priorAmount?: {
    // An exhausted sibling can survive a new measurement. Its timestamps
    // can coincide with that measurement's even when it came from an older read.
    readonly carried?: true;
    readonly usedPercent: number | null;
    readonly remainingPercent: number | null;
    readonly resetAt: string | null;
    readonly observedAtMs: number;
    readonly cachedAtMs: number;
  };
}

export interface ModelProviderSubscriptionUsageCache {
  // A read in progress leaves the previous observation and its age intact.
  // Replacing or clearing the account snapshot invalidates that read.
  readonly pendingRead?: {
    readonly id: string;
    readonly startedAtMs: number;
    readonly expiresAtMs: number;
  };
  // A failed forced read can preserve a warm snapshot. A miss must stay
  // due until a provider supplies a new measurement.
  readonly lastRead?: {
    readonly id: string;
    readonly outcome: "refreshed" | "preserved" | "miss";
    // A failed attempt can finish while another caller is still waiting
    // for a sibling. Keep the identity of the measurement it retained.
    readonly retainedUsageId?: string;
  };
  // Only needed when a forced read advances the public timestamp.
  readonly observedAtMs?: number;
  // Only values observed with the quota share its timestamp. Keep an
  // independent reading out of fields that older readers date by the quota.
  readonly separateBalance?: {
    readonly value: NonNullable<ModelProviderResponse["subscriptionCredits"]>;
    readonly observedAtMs: number;
  };
  readonly separateResetCount?: {
    readonly value: number;
    readonly observedAtMs: number;
  };
  // The optional expiry lookup can predate a forced quota refresh.
  readonly resetCreditExpiryTrustedUntilMs?: number;
  readonly antigravityQuotaRetryAfterMs?: number;
  readonly accountEmail?: string | null;
  readonly workspaceName?: string | null;
  readonly planType?: string | null;
  readonly subscriptionResetPeriod?: string | null;
  readonly subscriptionNextResetAt?: string | null;
  readonly subscriptionUsage?:
    | {
        readonly [Period in keyof Usage]: CachedWindow | null;
      }
    | null;
  readonly subscriptionCredits?: ModelProviderResponse["subscriptionCredits"];
  readonly subscriptionResetCredits?: number | null;
  readonly subscriptionResetCreditsNextExpiresAt?: string | null;
}
