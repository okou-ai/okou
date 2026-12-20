ALTER TABLE "iroh_relay_nodes" DROP CONSTRAINT "iroh_relay_nodes_hostname";--> statement-breakpoint
ALTER TABLE "iroh_relay_nodes" ADD CONSTRAINT "iroh_relay_nodes_hostname" CHECK (CASE
          WHEN "iroh_relay_nodes"."hostname" ~ '^[0-9.]+$' AND pg_input_is_valid("iroh_relay_nodes"."hostname", 'inet')
          THEN host("iroh_relay_nodes"."hostname"::inet) = "iroh_relay_nodes"."hostname"
            AND NOT (("iroh_relay_nodes"."hostname"::inet - inet '0.0.0.0') <@ int8multirange(int8range(0, 16777215, '[]'), int8range(167772160, 184549375, '[]'), int8range(1681915904, 1686110207, '[]'), int8range(2130706432, 2147483647, '[]'), int8range(2851995648, 2852061183, '[]'), int8range(2886729728, 2887778303, '[]'), int8range(3221225472, 3221225480, '[]'), int8range(3221225483, 3221225727, '[]'), int8range(3221225984, 3221226239, '[]'), int8range(3227017984, 3227018239, '[]'), int8range(3232235520, 3232301055, '[]'), int8range(3323068416, 3323199487, '[]'), int8range(3325256704, 3325256959, '[]'), int8range(3405803776, 3405804031, '[]'), int8range(3758096384, 4294967295, '[]')))
          ELSE length("iroh_relay_nodes"."hostname") <= 253
            AND "iroh_relay_nodes"."hostname" ~ '^([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?[.])+[a-z]([a-z0-9-]{0,61}[a-z0-9])?$'
            AND "iroh_relay_nodes"."hostname" !~ '(^|[.])(iroh[.](link|network)|n0[.](computer|network))$'
        END);--> statement-breakpoint
-- Access requires an explicit scope. Leave existing organization and subscription grants intact.
INSERT INTO "iroh_relay_nodes" ("hostname", "scope", "enabled")
VALUES ('49.233.36.41', 'cn-beijing', true);
