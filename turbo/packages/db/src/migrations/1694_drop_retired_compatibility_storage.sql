-- Drop retired storage that no serving or rollback-eligible API reads or writes.
-- #54190 retired email_outbox and kept mail_notifications.outbox_id out of every
-- runtime projection; #53143 moved system_storage_presigned_url_cache callers to
-- the last_requested_at-free runtime projection; #54175 replaced
-- users.free_member_invitation_attempts with org_plan_entitlements.free_member_limit
-- while every users query uses explicit columns; #54478 deleted the sole reader
-- of archived_proactive_workflow_runs.
-- The latest enforced API rollback floor (optional-storage-mount-path-completion-reader,
-- #54587) contains all four commits, so no supported API names these tables or
-- columns in any INSERT, SELECT or RETURNING projection.
-- RESTRICT fails instead of silently dropping an unexpected dependent object.
DROP TABLE "archived_proactive_workflow_runs" RESTRICT;--> statement-breakpoint
DROP TABLE "email_outbox" RESTRICT;--> statement-breakpoint
DROP INDEX "mail_notifications_outbox_unique";--> statement-breakpoint
DROP INDEX "idx_system_storage_presigned_url_cache_last_requested_at";--> statement-breakpoint
ALTER TABLE "mail_notifications" DROP COLUMN "outbox_id";--> statement-breakpoint
ALTER TABLE "system_storage_presigned_url_cache" DROP COLUMN "last_requested_at";--> statement-breakpoint
ALTER TABLE "users" DROP COLUMN "free_member_invitation_attempts";