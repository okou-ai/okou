CREATE TABLE "gmail_run_attachments" (
	"id" uuid PRIMARY KEY NOT NULL,
	"org_id" text NOT NULL,
	"user_id" text NOT NULL,
	"chat_thread_id" uuid NOT NULL,
	"input_event_id" uuid NOT NULL,
	"filename" text NOT NULL,
	"expires_at" timestamp NOT NULL
);
--> statement-breakpoint
CREATE INDEX "gmail_run_attachments_input_idx" ON "gmail_run_attachments" USING btree ("input_event_id");--> statement-breakpoint
CREATE INDEX "gmail_run_attachments_expiry_idx" ON "gmail_run_attachments" USING btree ("expires_at");