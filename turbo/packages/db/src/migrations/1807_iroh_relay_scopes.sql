CREATE TABLE "iroh_relay_nodes" (
	"id" uuid PRIMARY KEY DEFAULT gen_random_uuid() NOT NULL,
	"hostname" text NOT NULL,
	"scope" text NOT NULL,
	"enabled" boolean DEFAULT false NOT NULL,
	"priority" integer DEFAULT 0 NOT NULL,
	CONSTRAINT "iroh_relay_nodes_hostname_unique" UNIQUE("hostname"),
	CONSTRAINT "iroh_relay_nodes_scope" CHECK ("iroh_relay_nodes"."scope" ~ '^[a-z0-9][a-z0-9_-]{0,63}$'),
	CONSTRAINT "iroh_relay_nodes_hostname" CHECK (length("iroh_relay_nodes"."hostname") <= 253 AND "iroh_relay_nodes"."hostname" ~ '^([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?[.])+relay[.]okou[.](site|ai)$')
);
--> statement-breakpoint
CREATE TABLE "org_iroh_relay_scopes" (
	"org_id" text NOT NULL,
	"scope" text NOT NULL,
	CONSTRAINT "org_iroh_relay_scopes_org_id_scope_pk" PRIMARY KEY("org_id","scope"),
	CONSTRAINT "org_iroh_relay_scopes_scope" CHECK ("org_iroh_relay_scopes"."scope" ~ '^[a-z0-9][a-z0-9_-]{0,63}$')
);
--> statement-breakpoint
-- Preserve the existing directory order and prefer the dedicated nodes for eligible orgs.
INSERT INTO "iroh_relay_nodes" ("hostname", "scope", "enabled", "priority") VALUES
  ('ap-cn2.relay.okou.site', 'cn2-ap', true, 80),
  ('us-cn2.relay.okou.site', 'cn2-us', true, 70),
  ('wnam.relay.okou.site', 'standard', true, 60),
  ('enam.relay.okou.site', 'standard', true, 50),
  ('weur.relay.okou.site', 'standard', true, 40),
  ('eeur.relay.okou.site', 'standard', true, 30),
  ('apac.relay.okou.site', 'standard', true, 20),
  ('sam.relay.okou.site', 'standard', true, 10);
