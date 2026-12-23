import type {
  SharedSubscriptionUsage,
  SubscriptionCredentialState,
} from "@okouai/db/jsonb-contracts/model-provider-account";

import { parseRetryAfterDeadline } from "../../lib/retry-after";

const USAGE_AUTH_RETRY_AFTER_MS = 60 * 60 * 1000;
const USAGE_RATE_LIMIT_MIN_RETRY_AFTER_MS = 60 * 1000;
const USAGE_RATE_LIMIT_MAX_RETRY_AFTER_MS = 60 * 60 * 1000;

export function activeUsageBackoff(
  cache: SharedSubscriptionUsage | null,
  credential: SubscriptionCredentialState | null,
  nowMs: number,
) {
  const active = (deadline: number | undefined) => {
    return deadline !== undefined && deadline > nowMs ? deadline : undefined;
  };
  return {
    usageRetryAfterMs: active(cache?.usageRetryAfterMs),
    usageAuthRetryAfterMs: active(credential?.usageAuthRetryAfterMs),
  };
}

export function usageAuthRetryAfterMs(nowMs: number) {
  return nowMs + USAGE_AUTH_RETRY_AFTER_MS;
}

export function usageRateLimitRetryAfterMs(
  retryAfterHeader: string | null,
  nowMs: number,
): number {
  const minDeadline = nowMs + USAGE_RATE_LIMIT_MIN_RETRY_AFTER_MS;
  const maxDeadline = nowMs + USAGE_RATE_LIMIT_MAX_RETRY_AFTER_MS;
  const parsed = parseRetryAfterDeadline(retryAfterHeader, nowMs);
  if (parsed === undefined) {
    return minDeadline;
  }
  return Math.min(Math.max(parsed, minDeadline), maxDeadline);
}
