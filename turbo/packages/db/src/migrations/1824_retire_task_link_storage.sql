-- Require the reader-free API to be deployed and drained. Reject unexpected dependencies.
DO $$
DECLARE
  retired_tables CONSTANT text := '\mmarketing_(content_grants|handoff_limits)\M';
BEGIN
  -- RESTRICT cannot see references in string-bodied routines or protect
  -- application triggers owned by the tables themselves.
  IF EXISTS (
    SELECT FROM pg_catalog.pg_proc AS p
    JOIN pg_catalog.pg_namespace AS n ON n.oid = p.pronamespace
    WHERE n.nspname NOT IN ('pg_catalog', 'information_schema')
      AND p.prosrc ~* retired_tables
  ) OR EXISTS (
    SELECT FROM pg_catalog.pg_trigger AS t
    JOIN pg_catalog.pg_class AS c ON c.oid = t.tgrelid
    WHERE c.relnamespace = 'public'::regnamespace
      AND c.relname ~ retired_tables AND NOT t.tgisinternal
  ) THEN
    RAISE EXCEPTION 'Unexpected legacy task link routine or trigger dependency'
      USING ERRCODE = '2BP01';
  END IF;
END;
$$;
--> statement-breakpoint
DROP TABLE "marketing_content_grants" RESTRICT;--> statement-breakpoint
DROP TABLE "marketing_handoff_limits" RESTRICT;
