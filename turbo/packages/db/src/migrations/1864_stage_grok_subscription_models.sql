ALTER TABLE "model_routes" DROP CONSTRAINT "chk_model_routes_service_tiers";--> statement-breakpoint
ALTER TABLE "model_routes" ADD CONSTRAINT "chk_model_routes_service_tiers" CHECK ("model_routes"."service_tiers" <@ CASE WHEN "model_routes"."subscription_type" IS NULL OR "model_routes"."subscription_type" = 'grok' THEN ARRAY['priority']::text[] WHEN "model_routes"."subscription_type" = 'codex-oauth-token' THEN ARRAY['priority', 'ultrafast']::text[] ELSE ARRAY[]::text[] END AND ("model_routes"."default_service_tier" IS NULL OR "model_routes"."default_service_tier" = ANY("model_routes"."service_tiers")));--> statement-breakpoint

-- Keep all routes disabled until the personal subscription rollout is approved.
WITH registered AS (
  INSERT INTO run_model_catalog (model, display_name, short_name, sort_order, lineage_rank)
  VALUES
    ('grok-4.7', 'Grok 4.7', '4.7', 260, 100),
    ('grok-4.6', 'Grok 4.6', '4.6', 270, 100),
    ('grok-4.5', 'Grok 4.5', '4.5', 280, 100)
  RETURNING model
)
INSERT INTO model_routes (
  model, provider_type, concrete_provider_type, subscription_type, upstream_model,
  enabled, service_tiers, efforts, default_effort
)
SELECT
  model, 'grok', 'grok', 'grok', model, false,
  CASE WHEN model = 'grok-4.7' THEN ARRAY['priority'] ELSE ARRAY[]::text[] END,
  CASE WHEN model = 'grok-4.5' THEN ARRAY['low', 'medium', 'high']
       ELSE ARRAY['low', 'medium', 'high', 'xhigh']
  END,
  'high'
FROM registered;
