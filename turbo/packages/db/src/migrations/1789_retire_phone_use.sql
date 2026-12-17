-- API 3.70.1 (#57384) shipped #57388 and is the earliest rollback target.
-- Keep the cleanup job's 72-hour window for both creation and expiry.
DO $$
BEGIN
  IF EXISTS (
    SELECT FROM public.phone_use_operations
    WHERE greatest(created_at, expires_at) > timezone('UTC', now()) - interval '72 hours'
  ) THEN
    RAISE EXCEPTION 'Phone Use operations are still inside the retention window'
      USING ERRCODE = '55000';
  END IF;

  -- RESTRICT cannot see references in string-bodied routines or protect
  -- application triggers owned by the tables themselves.
  IF EXISTS (
    SELECT FROM pg_catalog.pg_proc AS p
    JOIN pg_catalog.pg_namespace AS n ON n.oid = p.pronamespace
    WHERE n.nspname NOT IN ('pg_catalog', 'information_schema')
      AND p.prosrc ~* '\mphone_use_(devices|operations)\M'
  ) OR EXISTS (
    SELECT FROM pg_catalog.pg_trigger
    WHERE tgrelid IN ('public.phone_use_operations'::regclass, 'public.phone_use_devices'::regclass)
      AND NOT tgisinternal
  ) THEN
    RAISE EXCEPTION 'Unexpected Phone Use routine or trigger dependency'
      USING ERRCODE = '2BP01';
  END IF;
END;
$$;
--> statement-breakpoint
UPDATE "user_feature_switches"
SET "switches" = "switches" - '_phoneUse',
    "updated_at" = timezone('UTC', now())
WHERE "switches" ? '_phoneUse';--> statement-breakpoint
DROP TABLE "phone_use_operations" RESTRICT;--> statement-breakpoint
DROP TABLE "phone_use_devices" RESTRICT;
