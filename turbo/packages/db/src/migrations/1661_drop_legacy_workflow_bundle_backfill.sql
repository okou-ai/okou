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

  SELECT count(*) FILTER (WHERE status = 'migrated') AS migrated,
    count(*) FILTER (WHERE status = 'canonical') AS canonical,
    count(*) FILTER (WHERE status = 'deleted') AS deleted
  INTO receipt
  FROM public.legacy_workflow_bundle_backfill;

  DELETE FROM public.background_jobs
  WHERE kind = 'legacy-workflow-bundle-backfill-attachment-cleanup'
    AND status = 'completed';
  GET DIAGNOSTICS removed_jobs = ROW_COUNT;

  DROP TABLE public.legacy_workflow_bundle_backfill RESTRICT;

  RAISE NOTICE 'Workflow backfill retirement: migrated=%, canonical=%, deleted=%, completed_jobs_removed=%',
    receipt.migrated, receipt.canonical, receipt.deleted, removed_jobs;
END;
$retire$;
