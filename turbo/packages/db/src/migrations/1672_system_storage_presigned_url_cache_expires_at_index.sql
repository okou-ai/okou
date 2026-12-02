-- okou:non-transactional
-- Support single-query expiry pruning without scanning the cache table.
SET lock_timeout = '1s';
--> statement-breakpoint
SET statement_timeout = '10min';
--> statement-breakpoint
-- Recover an invalid index left by an interrupted concurrent build.
DROP INDEX CONCURRENTLY IF EXISTS "idx_system_storage_presigned_url_cache_expires_at";
--> statement-breakpoint
CREATE INDEX CONCURRENTLY "idx_system_storage_presigned_url_cache_expires_at" ON "system_storage_presigned_url_cache" USING btree ("expires_at","cache_key");
--> statement-breakpoint
RESET statement_timeout;
--> statement-breakpoint
RESET lock_timeout;
