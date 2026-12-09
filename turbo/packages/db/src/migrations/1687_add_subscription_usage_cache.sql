ALTER TABLE "model_provider_accounts" ADD COLUMN "subscription_usage_cache" jsonb;--> statement-breakpoint
ALTER TABLE "model_provider_accounts" ADD COLUMN "subscription_usage_cached_at" timestamp;