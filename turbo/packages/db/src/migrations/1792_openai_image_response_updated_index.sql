-- okou:non-transactional
SET lock_timeout = '1s';
--> statement-breakpoint
SET statement_timeout = '10min';
--> statement-breakpoint
-- A failed concurrent build can leave an invalid index behind on retry.
DROP INDEX CONCURRENTLY IF EXISTS "idx_built_in_generation_jobs_openai_image_response_updated";
--> statement-breakpoint
CREATE INDEX CONCURRENTLY "idx_built_in_generation_jobs_openai_image_response_updated" ON "built_in_generation_jobs" USING btree ("updated_at") WHERE "built_in_generation_jobs"."request"->'__builtInGeneration'->>'providerTask' = 'image-response';
--> statement-breakpoint
RESET statement_timeout;
--> statement-breakpoint
RESET lock_timeout;
