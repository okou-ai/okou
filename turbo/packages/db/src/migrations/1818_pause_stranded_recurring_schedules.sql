-- Pause the 11 reviewed schedules that stalled before queue IDs were tracked.
-- A null next_run_at is also normal while a schedule is running. Match each
-- original owner, schedule and occurrence without publishing production IDs.
UPDATE public.workflow_automations
SET enabled = false,
    updated_at = timezone('UTC', now())
WHERE enabled
  AND kind = 'schedule'
  AND schedule_type IN ('cron', 'loop')
  AND official_blueprint_key IS NULL
  AND next_run_at IS NULL
  AND pending_schedule_event_id IS NULL
  AND updated_at = last_run_at
  AND encode(sha256(convert_to(jsonb_build_array(
    id, org_id, owner_user_id, workflow_id,
    schedule_type, cron_expression, interval_seconds, timezone,
    last_run_at, last_run_id, consecutive_failures
  )::text, 'UTF8')), 'hex') IN (
    '192bba8bedf1531d4656ffbe334befcf8350c0c3fb79c6b91b53b2df1e3ba4fd',
    '3ed3462630059297af67b1594ffb017ccbc9335e909e818d82441049f0e4dc4d',
    '4d4418ab5c71a5b54fce82a028469752f799f7a62fb4ee8a1158e7af7bfe2d20',
    '787b9521f2fca84083794edc9a2a0ff7d820eb35cd5aedcf46270ee9b99002df',
    'adf7b50d5aadeb15bdef6b78b7ea65839f5fa8dc69350bc6948be5b899faedff',
    'b907e6d38a0a6c0df7e89b3b2d7272eef44ced0980666903de27163004770c63',
    'bad9f32cb1167194384cc1e0c18401342b465feb8c77a3c2ea38dd8396ea78c4',
    'cd392e0796a64c562f864a39bbb122beedd66cb896e3900b761731beafc0d7ef',
    'd751fcb68b4a00b5d7f39f98c93c24dfb4c67414a1521f1d0933ddff45853c30',
    'd79943513a9bf01277a5cbd50519a366a342bc854016fdbc3d8e8ab8aa4b1049',
    'f96f415deec3fc89954159688d87f5173baa57c901f55041c8f85d375cc1075a'
  );
