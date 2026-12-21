-- RESTRICT catches tracked dependents, but not textual routine references
-- or user triggers owned by the tables being dropped.
DO $$
BEGIN
  IF EXISTS (
    SELECT FROM pg_catalog.pg_proc AS p
    JOIN pg_catalog.pg_namespace AS n ON n.oid = p.pronamespace
    WHERE n.nspname NOT IN ('pg_catalog', 'information_schema')
      AND p.prosrc ~* '\m(sandbox_nodes|sandbox_ports)\M'
  ) OR EXISTS (
    SELECT FROM pg_catalog.pg_trigger
    WHERE tgrelid IN ('public.sandbox_nodes'::regclass, 'public.sandbox_ports'::regclass)
      AND NOT tgisinternal
  ) THEN
    RAISE EXCEPTION 'Unexpected sandbox lease routine or trigger dependency'
      USING ERRCODE = '2BP01';
  END IF;
END;
$$;
--> statement-breakpoint
DROP TABLE "public"."sandbox_nodes", "public"."sandbox_ports" RESTRICT;
