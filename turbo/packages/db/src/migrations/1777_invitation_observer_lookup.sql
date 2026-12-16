-- okou:non-transactional
SET lock_timeout = '1s';
--> statement-breakpoint
SET statement_timeout = '10min';
--> statement-breakpoint
-- A failed concurrent build can leave an invalid index behind on retry.
DROP INDEX CONCURRENTLY IF EXISTS "idx_background_jobs_invitation_lookup";
--> statement-breakpoint
CREATE INDEX CONCURRENTLY "idx_background_jobs_invitation_lookup" ON "background_jobs" USING btree (("input"->>'claimId'),("input"->>'invitationId')) WHERE "background_jobs"."handler_version" = 1
            AND "background_jobs"."input"->>'claimId' IS NOT NULL
            AND "background_jobs"."input"->>'invitationId' IS NOT NULL;
--> statement-breakpoint
RESET statement_timeout;
--> statement-breakpoint
RESET lock_timeout;
