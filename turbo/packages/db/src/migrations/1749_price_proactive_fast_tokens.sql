-- Exact rates keep platform-paid fast usage eligible for hourly rollups.
INSERT INTO "usage_pricing" ("kind", "provider", "category", "unit_price", "unit_size")
SELECT 'model', '@preset/okou-proactive', category, 0, 1000000
FROM unnest(ARRAY[
  'tokens.input.fast',
  'tokens.output.fast',
  'tokens.cache_read.fast',
  'tokens.cache_creation.fast',
  'tokens.input.long_context.fast',
  'tokens.output.long_context.fast',
  'tokens.cache_read.long_context.fast',
  'tokens.cache_creation.long_context.fast'
]) AS categories(category)
ON CONFLICT ("kind", "provider", "category") DO NOTHING;
