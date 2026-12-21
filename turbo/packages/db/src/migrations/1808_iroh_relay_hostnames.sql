ALTER TABLE "iroh_relay_nodes" DROP CONSTRAINT "iroh_relay_nodes_hostname";--> statement-breakpoint
ALTER TABLE "iroh_relay_nodes" ADD CONSTRAINT "iroh_relay_nodes_hostname" CHECK (length("iroh_relay_nodes"."hostname") <= 253
          AND "iroh_relay_nodes"."hostname" ~ '^([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?[.])+[a-z]([a-z0-9-]{0,61}[a-z0-9])?$'
          AND "iroh_relay_nodes"."hostname" !~ '(^|[.])(iroh[.](link|network)|n0[.](computer|network))$');