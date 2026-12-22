CREATE TABLE "onboarding_suggestion_drafts" (
	"job_id" uuid PRIMARY KEY NOT NULL,
	"sources" jsonb NOT NULL,
	"title" text NOT NULL,
	"rationale" text NOT NULL,
	"label" text NOT NULL,
	"prompt" text NOT NULL
);
--> statement-breakpoint
ALTER TABLE "onboarding_suggestion_drafts" ADD CONSTRAINT "onboarding_suggestion_drafts_job_id_background_jobs_id_fk" FOREIGN KEY ("job_id") REFERENCES "public"."background_jobs"("id") ON DELETE cascade ON UPDATE no action;