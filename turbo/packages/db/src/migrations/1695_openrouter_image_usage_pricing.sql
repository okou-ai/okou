-- OpenRouter reports image spend in USD. One credit is 1,000 microdollars.
INSERT INTO "usage_pricing" ("kind", "provider", "category", "unit_price", "unit_size")
VALUES
  ('image', 'recraft/recraft-v4.1-vector', 'openrouter.cost_microusd', 1, 1000),
  ('image', 'bytedance-seed/seedream-5-5', 'openrouter.cost_microusd', 1, 1000),
  ('image', 'krea/krea-2-large', 'openrouter.cost_microusd', 1, 1000),
  ('image', 'google/gemini-nano-banana-2.1', 'openrouter.cost_microusd', 1, 1000),
  ('image', 'black-forest-labs/flux-3-1-image', 'openrouter.cost_microusd', 1, 1000),
  ('image', 'openai/gpt-image-2.6-sunburst', 'openrouter.cost_microusd', 1, 1000)
ON CONFLICT ("kind", "provider", "category") DO NOTHING;
