CREATE TABLE "run_diagnostics" (
	"run_id" uuid PRIMARY KEY NOT NULL,
	"thread_id" uuid NOT NULL,
	"completed_at" timestamp NOT NULL,
	"payload" jsonb NOT NULL
);
--> statement-breakpoint
ALTER TABLE "run_diagnostics" ADD CONSTRAINT "run_diagnostics_thread_id_chat_threads_id_fk" FOREIGN KEY ("thread_id") REFERENCES "public"."chat_threads"("id") ON DELETE cascade ON UPDATE no action;--> statement-breakpoint
CREATE INDEX "run_diagnostics_completed_idx" ON "run_diagnostics" USING btree ("completed_at","run_id");--> statement-breakpoint
CREATE INDEX "run_diagnostics_thread_idx" ON "run_diagnostics" USING btree ("thread_id");