-- okou:non-transactional
SET lock_timeout = '1s';
--> statement-breakpoint
SET statement_timeout = '10min';
--> statement-breakpoint
DROP INDEX CONCURRENTLY IF EXISTS "uq_projects_org_user_connection_path";
