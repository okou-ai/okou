-- Older API builds grant credits from INSERT ... RETURNING on get_started_claims.
-- Keep the once-per-user/day boundary even if those builds serve a retry after rollback.
CREATE FUNCTION public.reserve_legacy_checkin_claim() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
  day_owner text;
BEGIN
  INSERT INTO public.daily_check_ins (user_id, org_id, utc_day, source)
  VALUES (NEW.actor_user_id, NEW.org_id, NEW.source_key::date, 'legacy')
  ON CONFLICT (user_id, utc_day) DO UPDATE SET source = daily_check_ins.source
  RETURNING source INTO day_owner;

  IF day_owner = 'app' THEN
    RETURN NULL;
  END IF;
  RETURN NEW;
END;
$$;
--> statement-breakpoint
CREATE TRIGGER reserve_legacy_checkin_claim BEFORE INSERT ON public.get_started_claims
FOR EACH ROW WHEN (NEW.quest_key = 'checkin' AND NEW.source_key ~ '^[0-9]{4}-[0-9]{2}-[0-9]{2}$')
EXECUTE FUNCTION public.reserve_legacy_checkin_claim();
