LOCK TABLE public.legacy_workflow_bundle_backfill IN ACCESS EXCLUSIVE MODE;
--> statement-breakpoint
DO $retire$
DECLARE
  receipt record;
  removed_jobs bigint;
BEGIN
  IF EXISTS (
    SELECT 1 FROM public.legacy_workflow_bundle_backfill
    WHERE status NOT IN ('migrated', 'canonical', 'deleted')
  ) THEN
    RAISE EXCEPTION 'Cannot drop Workflow backfill state while unresolved work remains';
  END IF;

  IF EXISTS (
    SELECT 1 FROM public.background_jobs
    WHERE kind = 'legacy-workflow-bundle-backfill-attachment-cleanup'
      AND status <> 'completed'
  ) THEN
    RAISE EXCEPTION 'Cannot drop Workflow backfill state while migration cleanup is incomplete';
  END IF;

  SELECT count(*) FILTER (WHERE work.status = 'migrated') AS migrated,
    count(*) FILTER (WHERE work.status = 'canonical') AS canonical,
    count(*) FILTER (WHERE work.status = 'deleted') AS deleted,
    count(*) FILTER (WHERE workflow.id IS NULL) AS absent,
    count(*) FILTER (WHERE workflow.content_bundle->>'sha256' = work.verified_target_hash) AS matching,
    count(*) FILTER (WHERE workflow.updated_at > work.updated_at
      AND workflow.content_bundle->>'sha256' ~ '^[a-f0-9]{64}$'
      AND workflow.content_bundle->>'sha256' <> work.verified_target_hash) AS republished
  INTO receipt
  FROM public.legacy_workflow_bundle_backfill AS work
  LEFT JOIN public.workflows AS workflow ON workflow.id = work.workflow_id;

  IF receipt.migrated + receipt.canonical + receipt.deleted
      <> receipt.absent + receipt.matching + receipt.republished THEN
    RAISE EXCEPTION 'Cannot drop Workflow backfill state with unreconciled bundle references';
  END IF;

  DELETE FROM public.background_jobs
  WHERE kind = 'legacy-workflow-bundle-backfill-attachment-cleanup'
    AND status = 'completed';
  GET DIAGNOSTICS removed_jobs = ROW_COUNT;

  DROP TABLE public.legacy_workflow_bundle_backfill RESTRICT;

  RAISE NOTICE 'Workflow backfill retirement: migrated=%, canonical=%, deleted=%, absent=%, matching=%, republished=%, completed_jobs_removed=%',
    receipt.migrated, receipt.canonical, receipt.deleted, receipt.absent,
    receipt.matching, receipt.republished, removed_jobs;
END;
$retire$;
