-- okou:non-transactional
-- Fence concurrent run admissions on active_agent_runs and take a fresh snapshot
-- of built_in_generation_jobs after waiting, without touching agent_runs or
-- run_built_in_admissions.
CREATE OR REPLACE FUNCTION public.admit_run_built_in_image_generation(
  p_run_id uuid,
  p_generation_id uuid,
  p_org_id text,
  p_user_id text,
  p_request jsonb,
  p_now timestamp without time zone,
  p_max_in_flight integer,
  p_max_started integer,
  p_ttl_ms integer
) RETURNS text
LANGUAGE plpgsql
VOLATILE
SECURITY INVOKER
PARALLEL UNSAFE
AS $admit_run_built_in_image_generation$
DECLARE
  observed_now timestamp without time zone;
  started_count integer;
  active_count bigint;
BEGIN
  SELECT a.built_in_started_count
  INTO started_count
  FROM public.active_agent_runs AS a
  WHERE a.run_id = p_run_id
  FOR NO KEY UPDATE;

  IF NOT FOUND THEN
    RETURN 'run_not_active';
  END IF;

  observed_now := COALESCE(
    p_now,
    date_trunc('milliseconds', clock_timestamp() AT TIME ZONE 'UTC')
  );

  SELECT count(*)
  INTO active_count
  FROM public.built_in_generation_jobs AS j
  WHERE j.run_id = p_run_id
    AND j.type = 'image'
    AND j.status IN ('queued', 'running')
    AND j.created_at > observed_now - p_ttl_ms * interval '1 millisecond';

  IF active_count >= p_max_in_flight THEN
    RETURN 'concurrency_limit';
  END IF;

  IF started_count >= p_max_started THEN
    RETURN 'usage_limit';
  END IF;

  UPDATE public.active_agent_runs
  SET built_in_started_count = built_in_started_count + 1
  WHERE run_id = p_run_id;

  INSERT INTO public.built_in_generation_jobs (
    id,
    type,
    status,
    org_id,
    user_id,
    run_id,
    billing_run_id,
    billing_context,
    request,
    created_at,
    updated_at
  )
  VALUES (
    p_generation_id,
    'image',
    'queued',
    p_org_id,
    p_user_id,
    p_run_id,
    p_run_id,
    'run',
    p_request,
    observed_now,
    observed_now
  );

  RETURN 'admitted';
END;
$admit_run_built_in_image_generation$;
