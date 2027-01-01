import type { GrokUsageReport } from "@okouai/api-contracts/contracts/grok-usage";

export interface SubscriptionUsageWindowMetadata {
  readonly usedPercent: number | null;
  readonly remainingPercent: number | null;
  readonly resetAt: Date | null;
  readonly windowSeconds: number | null;
}

export interface SubscriptionModelUsageWindowMetadata extends SubscriptionUsageWindowMetadata {
  readonly key: string;
  readonly label: string;
}

export interface SubscriptionUsageMetadata {
  readonly fiveHour: SubscriptionUsageWindowMetadata | null;
  readonly weekly: SubscriptionUsageWindowMetadata | null;
  readonly modelWindows?: readonly SubscriptionModelUsageWindowMetadata[];
}

export interface SubscriptionCreditsMetadata {
  readonly balance: number | null;
  readonly unlimited: boolean;
}

export interface ObservedSubscription {
  readonly observedAtMs: number;
  readonly grokUsage?: GrokUsageReport;
  readonly subscriptionUsage?: SubscriptionUsageMetadata | null;
  readonly planType?: string | null;
  readonly workspaceName?: string | null;
  readonly subscriptionCredits?: SubscriptionCreditsMetadata | null;
  readonly subscriptionResetCredits?: number | null;
  readonly subscriptionResetCreditsNextExpiresAt?: string | null;
}
