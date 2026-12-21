-- The outgoing suggestions cron can fail until the new API takes traffic.
-- RESTRICT covers tracked dependencies. Check untracked routine bodies and
-- user triggers before removing the short-lived handoff table.
DO $$
BEGIN
  IF EXISTS (
    SELECT FROM pg_catalog.pg_proc AS p
    JOIN pg_catalog.pg_namespace AS n ON n.oid = p.pronamespace
    WHERE n.nspname NOT IN ('pg_catalog', 'information_schema')
      AND p.prosrc ~* '\mchat_instant\M'
  ) OR EXISTS (
    SELECT FROM pg_catalog.pg_trigger
    WHERE tgrelid = 'public.chat_instant'::regclass AND NOT tgisinternal
  ) THEN
    RAISE EXCEPTION 'Unexpected chat_instant routine or trigger dependency'
      USING ERRCODE = '2BP01';
  END IF;
END;
$$;
--> statement-breakpoint
UPDATE "user_feature_switches"
SET "switches" = "switches" - 'instantMode',
    "updated_at" = timezone('UTC', now())
WHERE "switches" ? 'instantMode';
--> statement-breakpoint
DELETE FROM "user_behavior_count"
WHERE "behavior_key" ~ '^instant_preview_[0-9]{4}-[0-9]{2}-[0-9]{2}$';
--> statement-breakpoint
DROP TABLE "chat_instant" RESTRICT;
