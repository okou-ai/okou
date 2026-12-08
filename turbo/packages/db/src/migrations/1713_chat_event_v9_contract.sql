-- okou:non-transactional
-- Chat Event V9 Release 2 (Contract + V8/V9 Snapshot transition).
-- Precondition: Release 1 (#54953) is live in production past the 5-minute
-- drain window and backfill-chat-events-v9 has converged to zero remaining
-- rows (0 user_id/org_id IS NULL rows and 0 output.followups rows).
SET lock_timeout = '1s';
--> statement-breakpoint
SET statement_timeout = '10min';
--> statement-breakpoint
-- Step 1: Tighten user_id and org_id to NOT NULL without holding an
-- ACCESS EXCLUSIVE lock across a table scan (PG12+: validate temporary NOT
-- VALID checks under SHARE UPDATE EXCLUSIVE, then SET NOT NULL proves
-- non-nullability from metadata alone and drops the temporary checks).
DO $$
BEGIN
  IF EXISTS (
    SELECT 1
    FROM information_schema.columns
    WHERE table_schema = 'public'
      AND table_name = 'chat_events'
      AND column_name = 'user_id'
      AND is_nullable = 'YES'
  ) AND NOT EXISTS (
    SELECT 1
    FROM pg_constraint
    WHERE conname = 'chat_events_v9_user_id_not_null_tmp'
      AND conrelid = 'public.chat_events'::regclass
  ) THEN
    ALTER TABLE "chat_events"
      ADD CONSTRAINT "chat_events_v9_user_id_not_null_tmp"
      CHECK ("user_id" IS NOT NULL)
      NOT VALID;
  END IF;
  IF EXISTS (
    SELECT 1
    FROM information_schema.columns
    WHERE table_schema = 'public'
      AND table_name = 'chat_events'
      AND column_name = 'org_id'
      AND is_nullable = 'YES'
  ) AND NOT EXISTS (
    SELECT 1
    FROM pg_constraint
    WHERE conname = 'chat_events_v9_org_id_not_null_tmp'
      AND conrelid = 'public.chat_events'::regclass
  ) THEN
    ALTER TABLE "chat_events"
      ADD CONSTRAINT "chat_events_v9_org_id_not_null_tmp"
      CHECK ("org_id" IS NOT NULL)
      NOT VALID;
  END IF;
END $$;
--> statement-breakpoint
DO $$
BEGIN
  IF EXISTS (
    SELECT 1
    FROM pg_constraint
    WHERE conname = 'chat_events_v9_user_id_not_null_tmp'
      AND conrelid = 'public.chat_events'::regclass
  ) THEN
    ALTER TABLE "chat_events"
      VALIDATE CONSTRAINT "chat_events_v9_user_id_not_null_tmp";
  END IF;
  IF EXISTS (
    SELECT 1
    FROM pg_constraint
    WHERE conname = 'chat_events_v9_org_id_not_null_tmp'
      AND conrelid = 'public.chat_events'::regclass
  ) THEN
    ALTER TABLE "chat_events"
      VALIDATE CONSTRAINT "chat_events_v9_org_id_not_null_tmp";
  END IF;
END $$;
--> statement-breakpoint
ALTER TABLE "chat_events"
  ALTER COLUMN "user_id" SET NOT NULL,
  ALTER COLUMN "org_id" SET NOT NULL;
--> statement-breakpoint
ALTER TABLE "chat_events"
  DROP CONSTRAINT IF EXISTS "chat_events_v9_user_id_not_null_tmp",
  DROP CONSTRAINT IF EXISTS "chat_events_v9_org_id_not_null_tmp";
--> statement-breakpoint
-- Step 2: Replace chat_events_event_type_check (removing output.followups)
-- using NOT VALID + VALIDATE CONSTRAINT.
DO $$
BEGIN
  IF EXISTS (
    SELECT 1
    FROM pg_constraint
    WHERE conname = 'chat_events_event_type_check'
      AND conrelid = 'public.chat_events'::regclass
      AND pg_get_constraintdef(oid) LIKE '%output.followups%'
  ) OR NOT EXISTS (
    SELECT 1
    FROM pg_constraint
    WHERE conname = 'chat_events_event_type_check'
      AND conrelid = 'public.chat_events'::regclass
  ) THEN
    ALTER TABLE "chat_events"
      DROP CONSTRAINT IF EXISTS "chat_events_event_type_check",
      ADD CONSTRAINT "chat_events_event_type_check" CHECK ("chat_events"."event_type" IN (
        'input.prompt',
        'input.automation',
        'input.budget',
        'input.rejected',
        'output.message',
        'output.error',
        'run.completed',
        'run.failed',
        'run.cancelled',
        'control.interrupt',
        'control.revoke',
        'usage.recorded'
      )) NOT VALID;
  END IF;
END $$;
--> statement-breakpoint
ALTER TABLE "chat_events"
  VALIDATE CONSTRAINT "chat_events_event_type_check";
--> statement-breakpoint
-- Step 3: Drop Release 1 temporary backfill/cleanup partial indexes.
-- Preserve permanent chat_events_manual_input_owner_created_idx.
DROP INDEX CONCURRENTLY IF EXISTS "chat_events_v9_owner_backfill_idx";
--> statement-breakpoint
DROP INDEX CONCURRENTLY IF EXISTS "chat_events_v9_followups_cleanup_idx";
--> statement-breakpoint
-- Step 4: Relax chat_event_snapshots.archive_schema_version to IN (8, 9) with
-- default 9 during the V8 -> V9 Snapshot convergence window (tightened back to
-- = 9 in Release 3).
DO $$
BEGIN
  IF EXISTS (
    SELECT 1
    FROM pg_constraint
    WHERE conname = 'chat_event_snapshots_archive_schema_version_check'
      AND conrelid = 'public.chat_event_snapshots'::regclass
      AND pg_get_constraintdef(oid) NOT LIKE '%9%'
  ) OR NOT EXISTS (
    SELECT 1
    FROM pg_constraint
    WHERE conname = 'chat_event_snapshots_archive_schema_version_check'
      AND conrelid = 'public.chat_event_snapshots'::regclass
  ) THEN
    ALTER TABLE "chat_event_snapshots"
      DROP CONSTRAINT IF EXISTS "chat_event_snapshots_archive_schema_version_check",
      ADD CONSTRAINT "chat_event_snapshots_archive_schema_version_check"
        CHECK ("chat_event_snapshots"."archive_schema_version" IN (8, 9)) NOT VALID,
      ALTER COLUMN "archive_schema_version" SET DEFAULT 9;
  ELSE
    ALTER TABLE "chat_event_snapshots"
      ALTER COLUMN "archive_schema_version" SET DEFAULT 9;
  END IF;
END $$;
--> statement-breakpoint
ALTER TABLE "chat_event_snapshots"
  VALIDATE CONSTRAINT "chat_event_snapshots_archive_schema_version_check";
--> statement-breakpoint
RESET statement_timeout;
--> statement-breakpoint
RESET lock_timeout;
