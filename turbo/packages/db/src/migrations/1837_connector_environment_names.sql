-- okou:non-transactional
SET lock_timeout = '1s';
--> statement-breakpoint
SET statement_timeout = '10min';
--> statement-breakpoint
-- A failed concurrent build can leave an invalid index behind on retry.
DROP INDEX CONCURRENTLY IF EXISTS "connector_catalog_entries_env_names_idx";
--> statement-breakpoint
CREATE INDEX CONCURRENTLY "connector_catalog_entries_env_names_idx" ON "connector_catalog_entries" USING gin (jsonb_path_query_array("auth_methods", '$[*].access.envBindings ? (@.type() == "object").keyvalue().key')) WITH (fastupdate=false);
--> statement-breakpoint
RESET statement_timeout;
--> statement-breakpoint
RESET lock_timeout;
