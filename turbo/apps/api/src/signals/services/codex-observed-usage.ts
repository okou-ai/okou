import type {
  SubscriptionUsageObservedBody,
  SubscriptionUsageObservedWindow,
} from "@okouai/api-contracts/contracts/subscription-usage-observation";

import type {
  SubscriptionCreditsMetadata,
  SubscriptionUsageMetadata,
  SubscriptionUsageWindowMetadata,
} from "./model-provider-subscription-usage.types";
import {
  codexResetWindow,
  codexUsageFromWindows,
  codexWindowPeriod,
  providerUsageWindow,
} from "./subscription-usage-windows";

const MAX_RFC3339_EPOCH_SECONDS = 253_402_300_799;

export interface ObservedCodexUsage {
  readonly planType: string | null;
  readonly usage: SubscriptionUsageMetadata | null;
  readonly credits: SubscriptionCreditsMetadata | null;
  readonly resetCredits: number | null;
  readonly resetPeriod: string | null;
  readonly nextResetAt: Date | null;
  readonly hasUsableData: boolean;
}

export function parseObservedCodexWindow(
  raw: SubscriptionUsageObservedWindow | undefined,
  observedAtMs: number,
): SubscriptionUsageWindowMetadata | null {
  if (!raw) {
    return null;
  }
  let resetAt: Date | null = null;
  if (
    raw.resetAtEpochSeconds !== undefined &&
    raw.resetAtEpochSeconds <= MAX_RFC3339_EPOCH_SECONDS
  ) {
    resetAt = new Date(raw.resetAtEpochSeconds * 1000);
  } else if (raw.resetAfterSeconds !== undefined) {
    const resetMs = observedAtMs + raw.resetAfterSeconds * 1000;
    if (resetMs <= MAX_RFC3339_EPOCH_SECONDS * 1000) {
      resetAt = new Date(resetMs);
    }
  }
  return providerUsageWindow({
    usedPercent: raw.usedPercent,
    resetAt,
    windowSeconds: raw.limitWindowSeconds,
  });
}

export function buildObservedCodexUsage(
  hostBody: SubscriptionUsageObservedBody,
  observedAtMs: number,
  nowMs: number,
): ObservedCodexUsage {
  const primary = parseObservedCodexWindow(
    hostBody.primaryWindow,
    observedAtMs,
  );
  const secondary = parseObservedCodexWindow(
    hostBody.secondaryWindow,
    observedAtMs,
  );
  const usage = codexUsageFromWindows(primary, secondary, nowMs);
  const resetWindow = codexResetWindow(
    usage?.fiveHour ?? null,
    usage?.weekly ?? null,
  );
  const trimmedPlan = hostBody.planType?.trim();
  const planType =
    trimmedPlan && trimmedPlan.toLowerCase() !== "unknown" ? trimmedPlan : null;
  const credits: SubscriptionCreditsMetadata | null = hostBody.credits
    ? {
        balance: hostBody.credits.balance,
        unlimited: hostBody.credits.unlimited,
      }
    : null;
  const resetCredits = hostBody.resetCreditsAvailableCount ?? null;
  const hasUsableData =
    usage !== null ||
    planType !== null ||
    credits !== null ||
    resetCredits !== null;

  return {
    planType,
    usage,
    credits,
    resetCredits,
    resetPeriod: codexWindowPeriod(resetWindow?.windowSeconds),
    nextResetAt: resetWindow?.resetAt ?? null,
    hasUsableData,
  };
}
