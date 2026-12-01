DELETE FROM public.background_jobs
WHERE kind = 'legacy-workflow-bundle-backfill-attachment-cleanup'
  AND status = 'completed';
--> statement-breakpoint
DROP TABLE public.legacy_workflow_bundle_backfill RESTRICT;
