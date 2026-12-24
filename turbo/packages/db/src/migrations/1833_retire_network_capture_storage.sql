-- #58978 stopped using both the per-event markers and the member preference.
-- They can still contain stale settings. Neither holds captured HTTP content.
LOCK TABLE public.chat_network_body_captures, public.org_members_metadata
  IN ACCESS EXCLUSIVE MODE;
--> statement-breakpoint
DO $$
BEGIN
  -- RESTRICT misses string-bodied routines and table-owned triggers.
  IF EXISTS (
    SELECT FROM pg_catalog.pg_proc AS p
    JOIN pg_catalog.pg_namespace AS n ON n.oid = p.pronamespace
    WHERE n.nspname NOT IN ('pg_catalog', 'information_schema')
      AND p.prosrc ~* '\m(chat_network_body_captures|capture_network_bodies_remaining)\M'
  ) OR EXISTS (
    SELECT FROM pg_catalog.pg_trigger
    WHERE tgrelid = 'public.chat_network_body_captures'::regclass AND NOT tgisinternal
  ) THEN
    RAISE EXCEPTION 'Unexpected network capture routine or trigger dependency'
      USING ERRCODE = '2BP01';
  END IF;

  -- DROP COLUMN also drops local indexes and constraints. Only the column's
  -- own default should disappear with it.
  IF EXISTS (
    SELECT FROM pg_catalog.pg_depend AS d
    JOIN pg_catalog.pg_attribute AS a
      ON a.attrelid = d.refobjid AND a.attnum = d.refobjsubid
    WHERE d.refclassid = 'pg_catalog.pg_class'::regclass
      AND a.attrelid = 'public.org_members_metadata'::regclass
      AND a.attname = 'capture_network_bodies_remaining'
      AND d.classid <> 'pg_catalog.pg_attrdef'::regclass
  ) THEN
    RAISE EXCEPTION 'Unexpected member capture preference dependency'
      USING ERRCODE = '2BP01';
  END IF;
END;
$$;
--> statement-breakpoint
DROP TABLE public.chat_network_body_captures RESTRICT;
--> statement-breakpoint
ALTER TABLE public.org_members_metadata DROP COLUMN capture_network_bodies_remaining RESTRICT;
