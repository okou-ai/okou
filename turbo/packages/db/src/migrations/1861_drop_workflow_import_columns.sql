-- okou:after-api-promotion
DROP INDEX IF EXISTS "idx_workflows_import_session";
--> statement-breakpoint
-- okou:after-api-promotion
ALTER TABLE "archived_proactive_workflows" DROP COLUMN IF EXISTS "import_source";
--> statement-breakpoint
-- okou:after-api-promotion
ALTER TABLE "archived_proactive_workflows" DROP COLUMN IF EXISTS "import_session_id";
--> statement-breakpoint
-- okou:after-api-promotion
ALTER TABLE "workflows" DROP COLUMN IF EXISTS "import_source";
--> statement-breakpoint
-- okou:after-api-promotion
ALTER TABLE "workflows" DROP COLUMN IF EXISTS "import_session_id";
