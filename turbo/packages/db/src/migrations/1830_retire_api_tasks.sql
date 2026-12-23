-- #58909 retired the producers and consumers. Keep the drain check and
-- the drop under the same lock so a late writer cannot slip between them.
LOCK TABLE public.api_tasks IN ACCESS EXCLUSIVE MODE;
--> statement-breakpoint
DO $$
BEGIN
  IF EXISTS (
    SELECT FROM public.api_tasks WHERE completed_at IS NULL AND failed_at IS NULL
  ) THEN
    RAISE EXCEPTION 'Unfinished API tasks remain' USING ERRCODE = '55000';
  END IF;

  -- RESTRICT cannot see string-bodied routines or protect table-owned triggers.
  IF EXISTS (
    SELECT FROM pg_catalog.pg_proc AS p
    JOIN pg_catalog.pg_namespace AS n ON n.oid = p.pronamespace
    WHERE n.nspname NOT IN ('pg_catalog', 'information_schema')
      AND p.prosrc ~* '\mapi_tasks\M'
  ) OR EXISTS (
    SELECT FROM pg_catalog.pg_trigger
    WHERE tgrelid = 'public.api_tasks'::regclass AND NOT tgisinternal
  ) THEN
    RAISE EXCEPTION 'Unexpected API task routine or trigger dependency'
      USING ERRCODE = '2BP01';
  END IF;
END;
$$;
--> statement-breakpoint
DROP TABLE public.api_tasks RESTRICT;
