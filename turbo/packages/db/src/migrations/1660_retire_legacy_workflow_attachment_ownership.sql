-- Keep the work table available to the outgoing API until it has drained.
DO $verify$
BEGIN
  IF EXISTS (
    SELECT 1 FROM public.legacy_workflow_bundle_backfill
    WHERE status NOT IN ('migrated', 'canonical', 'deleted')
  ) OR EXISTS (
    SELECT 1 FROM public.workflows AS workflow
    WHERE workflow.official_definition_name IS NULL
      AND (strpos(workflow.name, '--wf-') > 0
        OR right(workflow.name, length('--instruction')) = '--instruction')
      AND NOT EXISTS (
        SELECT 1 FROM public.legacy_workflow_bundle_backfill AS backfill
        WHERE backfill.workflow_id = workflow.id
          AND backfill.status IN ('migrated', 'canonical')
      )
  ) THEN
    RAISE EXCEPTION 'Cannot retire legacy Workflow attachment ownership while bundle backfill is incomplete';
  END IF;

  IF EXISTS (
    SELECT 1 FROM public.workflows AS workflow
    WHERE workflow.official_definition_name IS NULL
      AND workflow.attachments->>'kind' = 'bundle'
      AND (
        split_part(workflow.attachments->>'objectKey', '/', 2) IS DISTINCT FROM workflow.org_id
        OR split_part(workflow.attachments->>'objectKey', '/', 3) IS DISTINCT FROM workflow.id::text
      )
  ) THEN
    RAISE EXCEPTION 'Cannot retire legacy Workflow attachment ownership while foreign attachments remain';
  END IF;

  IF EXISTS (
    SELECT 1 FROM public.background_jobs
    WHERE kind = 'legacy-workflow-bundle-backfill-attachment-cleanup'
      AND status <> 'completed'
  ) THEN
    RAISE EXCEPTION 'Cannot retire legacy Workflow attachment ownership while migration cleanup is incomplete';
  END IF;
END;
$verify$;
--> statement-breakpoint
-- Preserve separate post-lock commands so an Automation's watch identity uses
-- the fresh snapshot after a preceding lock owner commits.
CREATE OR REPLACE FUNCTION public.delete_workflow_rows(
  p_org_id text,
  p_workflow_id uuid
) RETURNS jsonb
LANGUAGE plpgsql
VOLATILE
SECURITY INVOKER
PARALLEL UNSAFE
AS $workflow_deletion$
DECLARE
  locked_workflow record;
  observed_automations jsonb;
  removed_automations jsonb;
  attachment_key text;
  attachment_prefix text;
BEGIN
  SELECT workflow.id, workflow.org_id, workflow.attachments,
    workflow.name, workflow.owner_user_id,
    workflow.official_definition_name
  INTO locked_workflow
  FROM public.workflows AS workflow
  WHERE workflow.org_id = p_org_id AND workflow.id = p_workflow_id
  LIMIT 1 FOR UPDATE;
  IF NOT FOUND THEN
    RETURN jsonb_build_object('deleted', false);
  END IF;
  IF locked_workflow.official_definition_name IS NOT NULL THEN
    RAISE EXCEPTION USING
      ERRCODE = 'P0001',
      CONSTRAINT = 'workflow_deletion_official_protected',
      MESSAGE = 'Official Workflow installations are read-only';
  END IF;

  SELECT COALESCE(jsonb_agg(jsonb_build_object(
    'orgId', automation.org_id,
    'ownerUserId', automation.owner_user_id,
    'eventType', automation.event_type,
    'eventConfig', automation.event_config,
    'eventConnectorId', automation.event_connector_id
  )), '[]'::jsonb)
  INTO observed_automations
  FROM public.workflow_automations AS automation
  WHERE automation.workflow_id = locked_workflow.id;

  WITH removed AS (
    DELETE FROM public.workflow_automations
    WHERE workflow_id = locked_workflow.id
    RETURNING org_id, owner_user_id, event_type, event_config, event_connector_id
  )
  SELECT COALESCE(jsonb_agg(jsonb_build_object(
    'orgId', removed.org_id,
    'ownerUserId', removed.owner_user_id,
    'eventType', removed.event_type,
    'eventConfig', removed.event_config,
    'eventConnectorId', removed.event_connector_id
  )), '[]'::jsonb)
  INTO removed_automations FROM removed;

  DELETE FROM public.workflows WHERE id = locked_workflow.id;

  IF locked_workflow.attachments->>'kind' = 'bundle' THEN
    attachment_key := locked_workflow.attachments->>'objectKey';
    attachment_prefix := 'workflow-attachments/' || locked_workflow.org_id
      || '/' || locked_workflow.id::text || '/';
    IF attachment_key IS NULL
      OR left(attachment_key, length(attachment_prefix)) COLLATE "C"
        <> attachment_prefix COLLATE "C"
      OR NOT (attachment_key COLLATE "C"
        ~ '^workflow-attachments/[^/]+/[a-f0-9-]{36}/[a-f0-9-]{36}/archive[.]tar[.]gz$') THEN
      RAISE EXCEPTION USING
        ERRCODE = 'P0001',
        CONSTRAINT = 'workflow_deletion_attachment_owner',
        MESSAGE = 'Workflow attachment package has a foreign owner';
    END IF;
    INSERT INTO public.background_jobs
      (id, kind, handler_version, org_id, user_id, input)
    VALUES (
      gen_random_uuid(), 'workflow-attachment-cleanup', 1,
      locked_workflow.org_id, locked_workflow.owner_user_id,
      jsonb_build_object('workflowId', locked_workflow.id,
        'objectKey', attachment_key)
    );
  END IF;

  RETURN jsonb_build_object('deleted', true,
    'automations', observed_automations || removed_automations);
END;
$workflow_deletion$;
