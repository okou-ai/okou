DROP INDEX "idx_system_storage_presigned_url_cache_refresh_after";--> statement-breakpoint
DROP INDEX "idx_system_storage_presigned_url_cache_active_refresh";--> statement-breakpoint
DROP INDEX "idx_system_storage_presigned_url_cache_scope_refresh_after";--> statement-breakpoint
DROP INDEX "idx_system_storage_presigned_url_cache_scope_active_refresh";--> statement-breakpoint
ALTER TABLE "system_storage_presigned_url_cache" DROP COLUMN "refresh_after";