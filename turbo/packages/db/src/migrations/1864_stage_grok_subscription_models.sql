-- Grok Build exposes Fast as a separate model ID. Keep all routes disabled
-- until the personal subscription rollout is approved.
WITH registered AS (
  INSERT INTO run_model_catalog (model, display_name, short_name, sort_order, lineage_rank)
  VALUES
    ('grok-4.7', 'Grok 4.7', '4.7', 260, 100),
    ('grok-4.7-build-fast', 'Grok 4.7 Fast', '4.7 Fast', 270, 100),
    ('grok-4.6', 'Grok 4.6', '4.6', 280, 100),
    ('grok-4.5', 'Grok 4.5', '4.5', 290, 100)
  RETURNING model
)
INSERT INTO model_routes (
  model, provider_type, concrete_provider_type, subscription_type, upstream_model,
  enabled, service_tiers, efforts, default_effort
)
SELECT
  model, 'grok', 'grok', 'grok', model, false, ARRAY[]::text[],
  CASE WHEN model = 'grok-4.5' THEN ARRAY['low', 'medium', 'high']
       ELSE ARRAY['low', 'medium', 'high', 'xhigh']
  END,
  'high'
FROM registered;
