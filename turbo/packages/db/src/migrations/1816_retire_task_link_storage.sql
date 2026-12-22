-- Require the reader-free API to be deployed and drained. Reject unexpected dependencies.
DO $$
BEGIN
  -- RESTRICT cannot see references in string-bodied routines or protect
  -- application triggers owned by the tables themselves.
  IF EXISTS (
    SELECT FROM pg_catalog.pg_proc AS p
    JOIN pg_catalog.pg_namespace AS n ON n.oid = p.pronamespace
    WHERE n.nspname NOT IN ('pg_catalog', 'information_schema')
      AND p.prosrc ~* '\mmarketing_(content_grants|handoff_limits)\M'
  ) OR EXISTS (
    SELECT FROM pg_catalog.pg_trigger
    WHERE tgrelid IN ('public.marketing_content_grants'::regclass, 'public.marketing_handoff_limits'::regclass)
      AND NOT tgisinternal
  ) THEN
    RAISE EXCEPTION 'Unexpected legacy task link routine or trigger dependency'
      USING ERRCODE = '2BP01';
  END IF;
END;
$$;
--> statement-breakpoint
DROP TABLE "marketing_content_grants" RESTRICT;--> statement-breakpoint
DROP TABLE "marketing_handoff_limits" RESTRICT;
