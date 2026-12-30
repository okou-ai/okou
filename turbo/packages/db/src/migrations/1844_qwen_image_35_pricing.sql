-- fal charges per input image and output resolution. 1 USD = 1,000 credits.
-- https://fal.ai/models/alibaba/qwen-image-3.5/edit/api
INSERT INTO usage_pricing (kind, provider, category, unit_price, unit_size)
VALUES
  ('image', 'alibaba/qwen-image-3.5', 'input_image', 8, 1),
  ('image', 'alibaba/qwen-image-3.5', 'output_image.1k', 12, 1),
  ('image', 'alibaba/qwen-image-3.5', 'output_image.2k', 24, 1)
ON CONFLICT (kind, provider, category) DO NOTHING;
