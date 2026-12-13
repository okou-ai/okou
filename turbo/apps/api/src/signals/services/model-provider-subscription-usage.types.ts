export interface SubscriptionUsageWindowMetadata {
  readonly usedPercent: number | null;
  readonly remainingPercent: number | null;
  readonly resetAt: Date | null;
  readonly windowSeconds: number | null;
}

export interface SubscriptionUsageMetadata {
  // Provider preference order. Only the selected window is persisted.
  readonly fiveHour: readonly SubscriptionUsageWindowMetadata[];
  readonly weekly: readonly SubscriptionUsageWindowMetadata[];
}

export interface SubscriptionCreditsMetadata {
  readonly balance: number | null;
  readonly unlimited: boolean;
}
