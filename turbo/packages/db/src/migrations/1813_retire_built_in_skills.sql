-- Keep the inventory stable between the ownership check and the drop.
LOCK TABLE "public"."built_in_skills" IN ACCESS EXCLUSIVE MODE;
--> statement-breakpoint
DO $$
BEGIN
  IF EXISTS (
    SELECT FROM public.built_in_skills
    WHERE url NOT IN (
      'https://github.com/okou-ai/okou-skills/tree/main/computer-use',
      'https://github.com/okou-ai/okou-skills/tree/main/gen',
      'https://github.com/okou-ai/okou-skills/tree/main/workflow-setup'
    )
  ) THEN
    RAISE EXCEPTION 'Unexpected entry in the retired built-in Skill catalog';
  END IF;

  -- RESTRICT does not cover routine bodies or triggers owned by this table.
  IF EXISTS (
    SELECT FROM pg_catalog.pg_proc AS p
    JOIN pg_catalog.pg_namespace AS n ON n.oid = p.pronamespace
    WHERE n.nspname NOT IN ('pg_catalog', 'information_schema')
      AND p.prosrc ~* '\mbuilt_in_skills\M'
  ) OR EXISTS (
    SELECT FROM pg_catalog.pg_trigger
    WHERE tgrelid = 'public.built_in_skills'::regclass AND NOT tgisinternal
  ) THEN
    RAISE EXCEPTION 'Unexpected built_in_skills routine or trigger dependency'
      USING ERRCODE = '2BP01';
  END IF;
END;
$$;
--> statement-breakpoint
DROP TABLE "public"."built_in_skills" RESTRICT;
