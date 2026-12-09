-- Rename the built-in auto model display name from "Auto" to "Okou" while
-- keeping canonical model IDs ("auto", "okou-1.0") unchanged.
UPDATE run_model_catalog
SET display_name = 'Okou',
    updated_at = now()
WHERE model IN ('auto', 'okou-1.0')
  AND display_name = 'Auto';
