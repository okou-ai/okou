CREATE TABLE "model_provider_subscription_usage" (
	"id" uuid PRIMARY KEY DEFAULT gen_random_uuid() NOT NULL,
	"type" varchar(50) NOT NULL,
	"external_account_id" varchar(255),
	"binding_id" uuid,
	"subscription_usage_cache" jsonb NOT NULL,
	"subscription_usage_cached_at" timestamp,
	"subscription_reset_period" varchar(64),
	"subscription_next_reset_at" timestamp,
	"invalidated_at" timestamp,
	CONSTRAINT "subscription_usage_one_identity" CHECK (num_nonnulls("model_provider_subscription_usage"."external_account_id", "model_provider_subscription_usage"."binding_id") = 1 AND btrim("model_provider_subscription_usage"."external_account_id") <> '')
);
--> statement-breakpoint
ALTER TABLE "model_provider_accounts" ADD COLUMN "usage_credential" jsonb;--> statement-breakpoint
ALTER TABLE "model_provider_subscription_usage" ADD CONSTRAINT "model_provider_subscription_usage_binding_id_model_provider_accounts_id_fk" FOREIGN KEY ("binding_id") REFERENCES "public"."model_provider_accounts"("id") ON DELETE cascade ON UPDATE no action;--> statement-breakpoint
CREATE UNIQUE INDEX "idx_subscription_usage_external" ON "model_provider_subscription_usage" USING btree ("type","external_account_id");--> statement-breakpoint
CREATE UNIQUE INDEX "idx_subscription_usage_binding" ON "model_provider_subscription_usage" USING btree ("binding_id");
--> statement-breakpoint
-- Preserve credential evidence separately. A sibling's success must never
-- suppress this binding's authentication failure.
UPDATE model_provider_accounts
SET usage_credential = NULLIF(jsonb_strip_nulls(jsonb_build_object(
  'usageAuthRetryAfterMs', subscription_usage_cache->'usageAuthRetryAfterMs',
  'quotaObservedAtMs', floor(extract(epoch FROM subscription_usage_cached_at) * 1000),
  'creditObservedAtMs', CASE WHEN type = 'codex-oauth-token' THEN subscription_usage_cache->'metadataObservedAtMs' END,
  'profileObservedAtMs', CASE WHEN type = 'antigravity' THEN subscription_usage_cache->'metadataObservedAtMs'
                              ELSE subscription_usage_cache->'profileObservedAtMs' END,
  'workspaceName', subscription_usage_cache->'workspaceName',
  'accountEmail', subscription_usage_cache->'accountEmail',
  'codexWorkspaceConfirmed', CASE WHEN type = 'codex-oauth-token' AND
    (subscription_usage_cached_at IS NOT NULL OR subscription_usage_cache ?| ARRAY['profileObservedAtMs', 'metadataObservedAtMs', 'resetCreditExpiryObservedAtMs'])
    THEN true END
)), '{}'::jsonb)
WHERE subscription_usage_cache IS NOT NULL AND disconnected_at IS NULL AND NOT needs_reconnect;
--> statement-breakpoint
-- Rank quota, credit summaries and credit expiry separately. The two Codex
-- requests can complete in either order on different bindings.
WITH observations AS (
  SELECT id, type, nullif(btrim(external_account_id), '') AS external_id,
    CASE WHEN nullif(btrim(external_account_id), '') IS NULL THEN id END AS binding_id,
    subscription_usage_cache AS cache,
    CASE WHEN jsonb_typeof(subscription_usage_cache->'subscriptionUsage') = 'object'
         THEN subscription_usage_cached_at END AS measured_at,
    subscription_reset_period, subscription_next_reset_at,
    CASE WHEN type = 'codex-oauth-token' THEN greatest(
      (subscription_usage_cache->>'metadataObservedAtMs')::bigint,
      floor(extract(epoch FROM subscription_usage_cached_at) * 1000)::bigint
    ) END AS credits_at,
    (subscription_usage_cache->>'resetCreditExpiryObservedAtMs')::bigint AS expiry_at
  FROM model_provider_accounts
  WHERE disconnected_at IS NULL AND NOT needs_reconnect AND
    (subscription_usage_cache IS NOT NULL OR subscription_next_reset_at IS NOT NULL)
), ranked AS (
  SELECT *,
    row_number() OVER (identity_key ORDER BY measured_at DESC NULLS LAST, id) AS quota_rank,
    first_value(cache) OVER (identity_key ORDER BY credits_at DESC NULLS LAST, id) AS credits,
    first_value(cache) OVER (identity_key ORDER BY expiry_at DESC NULLS LAST, id) AS expiry,
    max(credits_at) OVER identity_key AS latest_credits,
    max(expiry_at) OVER identity_key AS latest_expiry,
    max((cache->>'lastUsageRequestAtMs')::bigint) OVER identity_key AS last_request,
    max((cache->>'usageRetryAfterMs')::bigint) OVER identity_key AS retry_after,
    max((cache->>'resetCreditCountValidFromMs')::bigint) OVER identity_key AS valid_from
  FROM observations
  WINDOW identity_key AS (PARTITION BY type, external_id, binding_id)
), snapshots AS (
  SELECT *,
    max(CASE WHEN expiry_at < latest_expiry THEN
      floor(extract(epoch FROM (cache->>'subscriptionResetCreditsNextExpiresAt')::timestamptz) * 1000)::bigint
    END) FILTER (WHERE (cache->>'subscriptionResetCreditsNextExpiresAt')::timestamptz <= to_timestamp(latest_expiry / 1000.0))
      OVER (PARTITION BY type, external_id, binding_id) AS crossed_expiry
  FROM ranked
)
INSERT INTO model_provider_subscription_usage
  (type, external_account_id, binding_id, subscription_usage_cached_at,
   subscription_reset_period, subscription_next_reset_at, subscription_usage_cache)
SELECT type, external_id, binding_id, measured_at, subscription_reset_period, subscription_next_reset_at,
  jsonb_strip_nulls(jsonb_build_object(
    'lastUsageRequestAtMs', last_request,
    'usageRetryAfterMs', retry_after,
    'metadataObservedAtMs', latest_credits,
    'resetCreditExpiryObservedAtMs', latest_expiry,
    'resetCreditCountValidFromMs', greatest(valid_from, crossed_expiry)
  ))
  -- Keep explicit nulls inside quota windows and credit objects.
  || CASE WHEN measured_at IS NULL THEN '{}'::jsonb ELSE
       jsonb_build_object('subscriptionUsage', cache->'subscriptionUsage') END
  || CASE WHEN latest_credits IS NULL THEN '{}'::jsonb ELSE
       jsonb_build_object('subscriptionCredits', credits->'subscriptionCredits',
                          'subscriptionResetCredits', credits->'subscriptionResetCredits') END
  || CASE WHEN latest_expiry IS NULL THEN '{}'::jsonb ELSE
       jsonb_build_object('subscriptionResetCreditsNextExpiresAt', expiry->'subscriptionResetCreditsNextExpiresAt') END
FROM snapshots
WHERE quota_rank = 1;
