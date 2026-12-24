-- Migration 1829 left these keys for outgoing readers. Keep binding-specific
-- observations and auth state, including on disconnected accounts.
WITH legacy AS (
  SELECT ARRAY[
    'subscriptionUsage',
    'subscriptionCredits',
    'subscriptionResetCredits',
    'subscriptionResetCreditsNextExpiresAt',
    'subscriptionResetPeriod',
    'subscriptionNextResetAt',
    'metadataObservedAtMs',
    'resetCreditExpiryObservedAtMs',
    'resetCreditCountValidFromMs',
    'lastUsageRequestAtMs',
    'usageRetryAfterMs'
  ] AS keys
)
UPDATE model_provider_accounts
SET subscription_usage_cache = subscription_usage_cache - legacy.keys
FROM legacy
WHERE jsonb_typeof(subscription_usage_cache) = 'object'
  AND subscription_usage_cache ?| legacy.keys;
--> statement-breakpoint
ALTER TABLE "model_provider_accounts" DROP COLUMN "subscription_reset_period";--> statement-breakpoint
ALTER TABLE "model_provider_accounts" DROP COLUMN "subscription_next_reset_at";--> statement-breakpoint
ALTER TABLE "model_provider_accounts" DROP COLUMN "subscription_usage_cached_at";
