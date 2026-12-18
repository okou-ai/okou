ALTER TABLE "last_thread_run_meta" ALTER COLUMN "last_run_id" DROP NOT NULL;--> statement-breakpoint
ALTER TABLE "last_thread_run_meta" ALTER COLUMN "completed_at" DROP NOT NULL;