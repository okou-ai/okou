ALTER TABLE "iroh_relay_nodes" ADD COLUMN "region" text;--> statement-breakpoint
-- Backfill the seeded directory once. Access scopes and display regions are independent.
UPDATE "iroh_relay_nodes" AS node
SET "region" = seed.region
FROM (VALUES
  ('ap-cn2.relay.okou.site', 'ap-cn2'),
  ('us-cn2.relay.okou.site', 'us-cn2'),
  ('wnam.relay.okou.site', 'wnam'),
  ('enam.relay.okou.site', 'enam'),
  ('weur.relay.okou.site', 'weur'),
  ('eeur.relay.okou.site', 'eeur'),
  ('apac.relay.okou.site', 'apac'),
  ('sam.relay.okou.site', 'sam'),
  ('49.233.36.41', 'cn-beijing')
) AS seed(hostname, region)
WHERE node."hostname" = seed.hostname;
