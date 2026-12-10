INSERT INTO "usage_pricing" ("kind", "provider", "category", "unit_price", "unit_size")
VALUES ('image', 'google/gemini-nano-banana-3', 'fal.cost_microusd', 1, 1000)
ON CONFLICT ("kind", "provider", "category") DO NOTHING;
