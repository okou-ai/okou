-- Image-tool orchestration uses pass-through OpenAI rates (1 USD = 1000 credits).
-- https://developers.openai.com/api/docs/models/gpt-6-luna (2026-12-15)
-- Keep GPT-4.1 prices for running jobs and settlements written before migration.
INSERT INTO usage_pricing (kind, provider, category, unit_price, unit_size)
VALUES
  ('model', 'openai/gpt-6-luna', 'tokens.input', 100, 1000000),
  ('model', 'openai/gpt-6-luna', 'tokens.cache_read', 10, 1000000),
  ('model', 'openai/gpt-6-luna', 'tokens.cache_creation', 125, 1000000),
  ('model', 'openai/gpt-6-luna', 'tokens.output', 500, 1000000),
  ('model', 'openai/gpt-6-luna', 'tokens.input.long_context', 200, 1000000),
  ('model', 'openai/gpt-6-luna', 'tokens.cache_read.long_context', 20, 1000000),
  ('model', 'openai/gpt-6-luna', 'tokens.cache_creation.long_context', 250, 1000000),
  ('model', 'openai/gpt-6-luna', 'tokens.output.long_context', 750, 1000000)
ON CONFLICT (kind, provider, category) DO NOTHING;
