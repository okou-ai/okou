-- Block concurrent bindings from the outgoing API before taking the inventory.
-- Existing private definitions must never become direct connectors.
ALTER TABLE "org_custom_connector_cloudflare_bindings" ADD CONSTRAINT "chk_custom_connector_binding_retired" CHECK (false) NOT VALID;--> statement-breakpoint
WITH retired AS (
  DELETE FROM "org_custom_connector_cloudflare_bindings"
  RETURNING "connector_id", "org_id"
)
UPDATE "org_custom_connectors" AS connector
SET "enabled" = false, "updated_at" = now()
FROM retired
WHERE connector."id" = retired."connector_id"
  AND connector."org_id" = retired."org_id";--> statement-breakpoint
ALTER TABLE "org_custom_connector_cloudflare_bindings" VALIDATE CONSTRAINT "chk_custom_connector_binding_retired";
